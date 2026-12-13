package org.metadatacenter.cedar.monitor;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.util.test.EmbeddedCedarMySql;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Monitor's relay of another server's answer, against a resource server that answers.
 *
 * <p>The search index pages start a rebuild and read its progress through the resource server. The
 * Monitor forwards the caller's own credential, so the resource server decides who may rebuild, and
 * passes the resource server's status and body through unchanged. A relay that answered for the
 * resource server, dropped its refusal, or sent a credential of its own would change who may rebuild
 * the index, so each case here checks what reached the resource server as well as what came back.
 */
@Tag("integration")
public class MonitorRelayTest {

  private static final String REGENERATE = "/command/regenerate-search-index";
  private static final String JOBS = "/jobs";
  private static final String LOCATION = "/jobs/rebuild-1";

  /** One request the resource server received. */
  private record Received(String method, String path, String authorization, String body) {}

  private static final List<Received> RECEIVED = new CopyOnWriteArrayList<>();
  private static volatile int answerStatus;
  private static volatile String answerBody;
  private static final HttpServer RESOURCE_SERVER = startResourceServer();

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_MONITOR_HTTP_PORT", "0");
    environment.put("CEDAR_MONITOR_ADMIN_PORT", "0");
    environment.put("CEDAR_REDIS_PERSISTENT_PORT", "1");
    environment.put("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    environment.put("CEDAR_OPENSEARCH_REST_PORT", "1");
    environment.put("CEDAR_TERMINOLOGY_SERVER_HOST", "127.0.0.1");
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", Integer.toString(RESOURCE_SERVER.getAddress().getPort()));
    environment.put("CEDAR_RESOURCE_SERVER_HOST", "127.0.0.1");
    environment.put("CEDAR_RESOURCE_HTTP_PORT", Integer.toString(RESOURCE_SERVER.getAddress().getPort()));
    environment.put("CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1");
    environment.put("CEDAR_ARTIFACT_HTTP_PORT", "1");
    environment.put("CEDAR_ARTIFACT_ADMIN_PORT", "1");
    CedarEnvironmentSource.setOverride(environment);
    EmbeddedCedarMySql.startAndRedirectEnvironment("CEDAR_LOG_MYSQL", Map.of());
    EmbeddedCedarNeo4j.startAndRedirectEnvironment();
  }

  private static final DropwizardTestSupport<MonitorServerConfiguration> SERVER =
      new DropwizardTestSupport<>(MonitorServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static String adminAuthHeader;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    CedarConfig cedarConfig =
        CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_MONITOR));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    adminAuthHeader = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
  }

  @AfterAll
  public static void oneTimeTearDown() {
    try {
      SERVER.after();
    } finally {
      RESOURCE_SERVER.stop(0);
    }
  }

  @BeforeEach
  void forgetEarlierRequests() {
    RECEIVED.clear();
  }

  /**
   * A rebuild is started with the caller's credential, and whatever the resource server answers, a
   * start, a refusal of the caller or a rebuild already running, reaches the caller as it was said.
   */
  @ParameterizedTest(name = "{0}")
  @CsvSource(delimiter = '|', value = {
      "202 | {\"started\":true,\"jobId\":\"rebuild-1\"}",
      "403 | {\"errorKey\":\"noPermission\",\"message\":\"The caller may not rebuild the search index\"}",
      "409 | {\"errorKey\":\"alreadyRunning\",\"message\":\"A rebuild is already running\"}"})
  void aRebuildIsTheResourceServersToStartOrRefuse(int status, String body) throws Exception {
    answer(status, body);

    HttpResponse<String> response = send(HttpRequest.newBuilder(monitor("/command/regenerate-search-index"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("{}")));

    assertEquals(status, response.statusCode(), response.body());
    assertEquals(body, response.body());
    String location = response.headers().firstValue("Location").orElse("");
    assertTrue(location.endsWith(LOCATION), "the relay passes the Location through: " + location);
    assertEquals(List.of(new Received("POST", REGENERATE, adminAuthHeader, "{\"force\":true}")), RECEIVED);
  }

  /** The progress of a rebuild is the resource server's answer, read with the caller's credential. */
  @Test
  void aRebuildsProgressIsTheResourceServersAnswer() throws Exception {
    String progress = "{\"jobId\":\"rebuild-1\",\"state\":\"RUNNING\"}";
    answer(200, progress);

    HttpResponse<String> response = send(HttpRequest.newBuilder(monitor(LOCATION)).GET());

    assertEquals(200, response.statusCode(), response.body());
    assertEquals(progress, response.body());
    assertEquals(List.of(new Received("GET", LOCATION, adminAuthHeader, "")), RECEIVED);
  }

  /** The listing is relayed with the query it was sent, so the resource server applies its own rules. */
  @ParameterizedTest(name = "{0}")
  @CsvSource(delimiter = '|', value = {
      "200 | {\"jobs\":[]}",
      "400 | {\"errorKey\":\"badKind\",\"message\":\"This server runs no job of kind rules\"}"})
  void theJobListingIsTheResourceServersAnswer(int status, String body) throws Exception {
    answer(status, body);

    HttpResponse<String> response = send(HttpRequest.newBuilder(monitor(JOBS + "?kind=search-index&limit=1")).GET());

    assertEquals(status, response.statusCode(), response.body());
    assertEquals(body, response.body());
    assertEquals(List.of(new Received("GET", JOBS + "?kind=search-index&limit=1", adminAuthHeader, "")), RECEIVED);
  }

  @Test
  void pagingLinksUseTheCallerFacingPathAndKeepEncodedRepeatedParameters() throws Exception {
    String query = "kind=search-index&limit=1&offset=2&filter=a%2Fb&filter=c%20d";
    answer(200, "{\"jobs\":[],\"paging\":{\"first\":\"http://127.0.0.1:9007/jobs?" + query
        + "\",\"next\":null},\"totalCount\":3}");
    HttpResponse<String> response = send(HttpRequest.newBuilder(monitor(JOBS + "?" + query)).GET());
    assertEquals(200, response.statusCode(), response.body());
    var body = org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER.readTree(response.body());
    assertEquals(monitor(JOBS) + "?" + query, body.path("paging").path("first").asText());
    assertTrue(body.path("paging").path("next").isNull());
    assertEquals(3, body.path("totalCount").asInt());
    assertEquals(List.of(new Received("GET", JOBS + "?" + query, adminAuthHeader, "")), RECEIVED);
    assertTrue(response.headers().firstValue("Location").orElseThrow().endsWith(LOCATION));
  }

  @Test
  void pagingLinksKeepTheHttpsOriginForwardedByIngress() throws Exception {
    answer(200, "{\"jobs\":[],\"paging\":{\"first\":\"http://127.0.0.1:9007/jobs?offset=0&limit=1\"}}");
    HttpResponse<String> response = send(HttpRequest.newBuilder(monitor(JOBS + "?limit=1"))
        .header("X-Forwarded-Proto", "https")
        .header("X-Forwarded-Host", "monitor.example.org").GET());
    assertEquals(200, response.statusCode(), response.body());
    var body = org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER.readTree(response.body());
    assertEquals("https://monitor.example.org/jobs?offset=0&limit=1",
        body.path("paging").path("first").asText());
  }

  /** The status route the job listing replaced is gone rather than kept as an alias. */
  @Test
  void theFormerJobStatusRouteIsGone() throws Exception {
    answer(200, "{}");

    HttpResponse<String> response = send(HttpRequest.newBuilder(monitor("/search-index/job-status")).GET());

    assertEquals(404, response.statusCode(), response.body());
    assertEquals(List.of(), RECEIVED, "nothing reached the resource server");
  }

  @ParameterizedTest
  @CsvSource({"/terminology-report,200", "/terminology-report/DOID,200", "/terminology-report/UNKNOWN,404",
      "/terminology-report,503"})
  void relaysTerminologyWithCallerCredential(String path, int status) throws Exception {
    answer(status, "{\"data\":true}");
    var response = send(HttpRequest.newBuilder(monitor(path)).GET());
    assertEquals(status, response.statusCode(), response.body());
    assertEquals(answerBody, response.body());
    assertEquals(List.of(new Received("GET", path, adminAuthHeader, "")), RECEIVED);
  }

  private static void answer(int status, String body) {
    answerStatus = status;
    answerBody = body;
  }

  private static URI monitor(String path) {
    return URI.create("http://localhost:" + SERVER.getLocalPort() + path);
  }

  private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return CLIENT.send(request.header("Authorization", adminAuthHeader).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  // The resource server

  private static HttpServer startResourceServer() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", MonitorRelayTest::answer);
      server.start();
      return server;
    } catch (IOException e) {
      throw new IllegalStateException("Could not bind the stub resource server", e);
    }
  }

  private static void answer(HttpExchange exchange) throws IOException {
    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    String query = exchange.getRequestURI().getRawQuery();
    String path = exchange.getRequestURI().getRawPath() + (query == null ? "" : "?" + query);
    RECEIVED.add(new Received(exchange.getRequestMethod(), path,
        exchange.getRequestHeaders().getFirst("Authorization"), body));
    byte[] payload = answerBody.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.getResponseHeaders().set("Location", LOCATION);
    exchange.sendResponseHeaders(answerStatus, payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }
}
