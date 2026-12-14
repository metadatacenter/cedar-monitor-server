package org.metadatacenter.cedar.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.logging.dao.query.LogQueryDAO;
import org.metadatacenter.server.logging.query.LogQueryResults.QueryResult;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceIndexResource;
import org.metadatacenter.cedar.util.dw.CedarServerInsightReportResource;
import org.metadatacenter.util.test.EmbeddedCedarMySql;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.RouteSurface;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pins the monitor server's authorization contract. Every monitor endpoint is guarded twice — it
 * asserts {@code LoggedIn} and then requires the {@code MONITOR_READ} permission — and nothing
 * else in the suite covered that. These are administrative endpoints exposing counts, queue depths
 * and per-resource internals, so the gate silently disappearing is the regression worth catching.
 *
 * <p>Three cases per route:
 * <ul>
 *   <li>no credentials → 401,</li>
 *   <li>a normal user (default/template-creator/metadata-creator roles, no monitor role) → 403,</li>
 *   <li>the admin user (every role, so it holds MONITOR_READ) → past both gates.</li>
 * </ul>
 *
 * <p>The admin case deliberately asserts only that the request is neither 401 nor 403: monitor
 * endpoints read OpenSearch, Redis and the graph, and OpenSearch and Redis are dead ports here, so
 * the response after the gate may be an error rather than 200. The graph and the log database are
 * embedded.
 */
@Tag("integration")
public class MonitorRoutesAndPermissionsTest {

  private static final LogQueryDAO LOG_QUERY_DAO = mock(LogQueryDAO.class);

  static {
    // Must run before the test support boots the server, which reads the port env vars. Ports are
    // assigned by the OS, so they cannot collide with the dev server or another test. Redis goes to a dead
    // port: no live Redis is needed to boot, and no probe here gets far enough to need one.
    //
    // The artifact server needs its application port deadened, not just its admin port, because a
    // health check proxies to the application connector. Deadening only the admin port left the
    // proxy free to reach whatever answered on the real application port, so the outage case below
    // depended on no CEDAR stack running on the machine.
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_MONITOR_HTTP_PORT", "0");
    environment.put("CEDAR_MONITOR_ADMIN_PORT", "0");
    environment.put("CEDAR_REDIS_PERSISTENT_PORT", "1");
    environment.put("CEDAR_TERMINOLOGY_SERVER_HOST", "127.0.0.1");
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "1");
    environment.put("CEDAR_RESOURCE_SERVER_HOST", "127.0.0.1");
    environment.put("CEDAR_RESOURCE_HTTP_PORT", "1");
    environment.put("CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1");
    environment.put("CEDAR_ARTIFACT_HTTP_PORT", "1");
    environment.put("CEDAR_ARTIFACT_ADMIN_PORT", "1");
    // The graph and the log database are embedded, and OpenSearch is a dead port, so no route reads
    // the developer's stores and the suite's result does not depend on what is running here.
    environment.put("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
    environment.put("CEDAR_OPENSEARCH_REST_PORT", "1");
    CedarEnvironmentSource.setOverride(environment);
    EmbeddedCedarMySql.startAndRedirectEnvironment("CEDAR_LOG_MYSQL", Map.of());
    EmbeddedCedarNeo4j.startAndRedirectEnvironment();
  }

  private static final DropwizardTestSupport<MonitorServerConfiguration> SERVER =
      new DropwizardTestSupport<>(TestMonitorServerApplication.class,
          ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  /**
   * Every monitor resource class that declares endpoints, read from what the booted application
   * actually registered.
   *
   * <p>A hand-maintained list asserts what its author remembered, not what the application
   * registers: a resource added to {@code MonitorServerApplication} and left out of the list is a
   * route this suite silently stops probing, which is the regression the suite exists to catch.
   * {@code IndexResource} is excluded because it is deliberately outside both gates.
   */
  private static List<Class<?>> resourceClasses() {
    ResourceConfig resourceConfig = SERVER.getEnvironment().jersey().getResourceConfig();
    List<Object> registeredComponents = new ArrayList<>();
    registeredComponents.addAll(resourceConfig.getInstances());
    registeredComponents.addAll(resourceConfig.getSingletons());
    registeredComponents.addAll(resourceConfig.getClasses());
    registeredComponents.addAll(resourceConfig.getResources());
    return RouteSurface.registeredResourceClasses(registeredComponents, "org.metadatacenter").stream()
        .filter(resourceClass -> !CedarMicroserviceIndexResource.class.isAssignableFrom(resourceClass))
        .toList();
  }

  private static String normalUserAuthHeader;
  private static String adminUserAuthHeader;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    when(LOG_QUERY_DAO.dbTimeShare(any(Instant.class), any(Instant.class), anyInt(), anyInt()))
        .thenReturn(new QueryResult(List.of(), List.of(), 0, false, null, 0, true,
            "test fixture", List.of()));
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_MONITOR);
    CedarConfig cedarConfig = CedarConfig.getInstance(environment);
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    normalUserAuthHeader = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    adminUserAuthHeader = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
  }

  /** The authorization sweep must not turn into an analytics benchmark over the developer's logs. */
  public static class TestMonitorServerApplication extends MonitorServerApplication {
    @Override
    protected LogQueryDAO createLogQueryDAO() {
      return LOG_QUERY_DAO;
    }
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
  }

  @Test
  public void everyRouteRejectsAnUnauthenticatedRequest() {
    RouteSurface.assertEveryRouteAnswers(
        "http://localhost:" + SERVER.getLocalPort(),
        RouteSurface.endpoints(resourceClasses()),
        401);
  }

  @Test
  public void everyRouteDeniesAUserWithoutTheMonitorPermission() {
    StringBuilder failures = new StringBuilder();
    List<RouteSurface.Endpoint> endpoints = RouteSurface.endpoints(resourceClasses());
    // Guard against a vacuous pass: these assertions live inside a loop, so an empty surface would
    // silently assert nothing.
    Assertions.assertFalse(endpoints.isEmpty(), "No monitor endpoints found by reflection");
    for (RouteSurface.Endpoint endpoint : endpoints) {
      int status = statusWithAuth(endpoint, normalUserAuthHeader, failures);
      if (status > 0 && status != 403) {
        failures.append(endpoint.key()).append(": expected 403 for a user without MONITOR_READ but got ")
            .append(status).append('\n');
      }
    }
    Assertions.assertEquals(0, failures.length(),
        "Monitor endpoints did not deny a user lacking MONITOR_READ:\n" + failures);
  }

  @Test
  public void everyRouteAdmitsTheAdminUserPastBothGates() {
    StringBuilder failures = new StringBuilder();
    List<RouteSurface.Endpoint> endpoints = RouteSurface.endpoints(resourceClasses());
    Assertions.assertFalse(endpoints.isEmpty(), "No monitor endpoints found by reflection");
    for (RouteSurface.Endpoint endpoint : endpoints) {
      int status = statusWithAuth(endpoint, adminUserAuthHeader, failures);
      if (status == 401 || status == 403) {
        failures.append(endpoint.key()).append(": admin holding MONITOR_READ was rejected with ")
            .append(status).append('\n');
      } else if (status == 404 || status == 405) {
        failures.append(endpoint.key()).append(": got ").append(status)
            .append(" - the route vanished or changed verb\n");
      }
    }
    Assertions.assertEquals(0, failures.length(),
        "Monitor endpoints did not admit an authorized admin:\n" + failures);
  }

  /**
   * The insight reports, which every CEDAR server carries, describe the server's memory, threads and
   * configuration. A user without MONITOR_READ is refused each one, and the administrator, who holds it,
   * is served each one.
   */
  @Test
  public void theInsightReportsAreServedOnlyToAHolderOfTheMonitorPermission() {
    StringBuilder failures = new StringBuilder();
    List<RouteSurface.Endpoint> endpoints = RouteSurface.endpoints(CedarServerInsightReportResource.class);
    Assertions.assertEquals(6, endpoints.size(), endpoints.toString());
    for (RouteSurface.Endpoint endpoint : endpoints) {
      int refused = statusWithAuth(endpoint, normalUserAuthHeader, failures);
      int served = statusWithAuth(endpoint, adminUserAuthHeader, failures);
      if (refused != 403 || served != 200) {
        failures.append(endpoint.key()).append(": ordinary user ").append(refused).append(", administrator ")
            .append(served).append('\n');
      }
    }
    Assertions.assertEquals(0, failures.length(), failures.toString());
  }

  @Test
  public void resourceLookupPreservesExplicitIdentitiesAndResolvesTypedSelectors() throws Exception {
    String selector = "templates/12345678-abcd-1234-abcd-123456789012";
    CedarConfig config = CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_MONITOR));
    Map<String, String> cases = Map.of(
        "https://repo.metadatacenter.net/" + selector, "https://repo.metadatacenter.net/" + selector,
        "https://example.org/" + selector, "https://example.org/" + selector,
        selector, config.getLinkedDataUtil().resolveResourceId(selector));
    for (Map.Entry<String, String> entry : cases.entrySet()) {
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://localhost:" + SERVER.getLocalPort()
              + "/resources/lookup?q=" + URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)))
          .header("Authorization", adminUserAuthHeader)
          .GET().build();
      HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
      Assertions.assertEquals(200, response.statusCode(), response.body());
      JsonNode result = JsonMapper.STRICT_MAPPER.readTree(response.body());
      Assertions.assertTrue(result.path("success").asBoolean(), response.body());
      Assertions.assertEquals(entry.getValue(), result.path("resourceIdString").asText(), response.body());
      Assertions.assertEquals("inputString", result.path("resourceIdSource").asText(), response.body());
    }
  }

  @Test
  void releaseImpactRequiresCurrentAdminPermissionsIdentityAndApprovedBytes(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
    var settings = SERVER.getConfiguration();
    var config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_MONITOR));
    var users = TestAuthUtil.getInMemoryUserService(config);
    var admin = TestAuthUtil.getAdminUser(config);
    var viewer = TestAuthUtil.getTestUser1(config);
    var monitor = org.metadatacenter.server.security.model.auth.CedarPermission.MONITOR_READ.getPermissionName();
    String route = "/release-impact";
    Assertions.assertEquals(204, adminGet(route).statusCode());
    try {
      String json = java.nio.file.Files.readString(
          java.nio.file.Path.of(ResourceHelpers.resourceFilePath("release-impact.json")))
          .replace("1800000000", Long.toString(Instant.now().getEpochSecond()));
      var file = java.nio.file.Files.writeString(temp.toRealPath().resolve("approved.json"), json);
      settings.releaseImpactFile = file.toString();
      settings.releaseImpactSha256 = java.util.HexFormat.of().formatHex(
          java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(file)));
      settings.releaseImpactAdministrator = admin.getId();
      HttpResponse<String> response = adminGet(route);
      Assertions.assertEquals(200, response.statusCode(), response.body());
      Assertions.assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
      var body = JsonMapper.STRICT_MAPPER.readTree(response.body());
      Assertions.assertEquals(25, body.path("counts").path("fields").intValue());
      Assertions.assertEquals(5, body.path("counts").path("unresolved").intValue());
      Assertions.assertFalse(body.has("corpus") || body.has("run") || body.has("manifestSha256"));

      users.replaceRolesAndPermissions(viewer.getResourceId(), List.of(), List.of(monitor));
      URI uri = URI.create("http://localhost:" + SERVER.getLocalPort() + route);
      var denied = CLIENT.send(HttpRequest.newBuilder(uri).header("Authorization", normalUserAuthHeader)
          .GET().build(), HttpResponse.BodyHandlers.ofString());
      Assertions.assertEquals(403, denied.statusCode());
      Assertions.assertFalse(denied.body().contains("EXAMPLE"));
      settings.releaseImpactAdministrator = viewer.getId();
      Assertions.assertEquals(403, adminGet(route).statusCode());
      settings.releaseImpactAdministrator = admin.getId();
      users.replaceRolesAndPermissions(admin.getResourceId(), List.of(), List.of(monitor));
      Assertions.assertEquals(403, adminGet(route).statusCode());
      users.createUser(admin);
      java.nio.file.Files.writeString(file, json + " ");
      Assertions.assertEquals(204, adminGet(route).statusCode());
      java.nio.file.Files.delete(file);
      Assertions.assertEquals(204, adminGet(route).statusCode());
    } finally {
      users.createUser(viewer);
      users.createUser(admin);
      settings.releaseImpactAdministrator = "";
      settings.releaseImpactFile = "";
      settings.releaseImpactSha256 = "";
    }
  }

  private static HttpResponse<String> adminGet(String path) throws Exception {
    return CLIENT.send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Authorization", adminUserAuthHeader)
        .GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode lookUp(String input) throws Exception {
    HttpResponse<String> response = adminGet("/resources/lookup"
        + (input == null ? "" : "?q=" + URLEncoder.encode(input, StandardCharsets.UTF_8)));
    Assertions.assertEquals(200, response.statusCode(), input + ": " + response.body());
    return JsonMapper.STRICT_MAPPER.readTree(response.body());
  }

  /** A workbench address names its artifact in its path or in its query, and both are read. */
  @Test
  public void resourceLookupFindsTheArtifactInAPastedAddressPathOrQuery() throws Exception {
    String uuid = "12345678-abcd-1234-abcd-123456789012";
    CedarConfig config = CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_MONITOR));
    String template = config.getLinkedDataUtil().resolveResourceId("templates/" + uuid);

    JsonNode byPath = lookUp("https://cedar.metadatacenter.org/templates/" + uuid + "?folderId=x");
    Assertions.assertTrue(byPath.path("success").asBoolean(), byPath.toString());
    Assertions.assertEquals("path", byPath.path("resourceIdSource").asText(), byPath.toString());
    Assertions.assertEquals(template, byPath.path("resourceIdString").asText());

    JsonNode byQuery = lookUp("https://cedar.metadatacenter.org/instances/create?folderId&templateId="
        + URLEncoder.encode(template, StandardCharsets.UTF_8));
    Assertions.assertTrue(byQuery.path("success").asBoolean(), byQuery.toString());
    Assertions.assertEquals("queryString", byQuery.path("resourceIdSource").asText(), byQuery.toString());
    Assertions.assertEquals(template, byQuery.path("resourceIdString").asText());
  }

  /** Whatever a user pasted, the answer is 200 and says why nothing was found. */
  @Test
  public void resourceLookupAnswersEveryInputAndNamesThePhaseThatFoundNothing() throws Exception {
    for (String input : new String[]{null, "", "  ", "nothing here", "https://example.org/a b",
        "https://cedar.metadatacenter.org/dashboard?id", "templates/", "/folders/%zz"}) {
      JsonNode result = lookUp(input);
      Assertions.assertFalse(result.path("success").asBoolean(), input + ": " + result);
      Assertions.assertEquals("", result.path("resourceIdString").asText(), input + ": " + result);
      Assertions.assertFalse(result.path("errorPhase").asText().isEmpty(), input + ": " + result);
    }
  }

  /**
   * Estimates by default and exact counts on request, each per table and totalled per database, for
   * every schema the log datasource can see.
   */
  @Test
  public void mySqlCountsReportEstimatesOrExactCountsForEveryTable() throws Exception {
    for (boolean exact : new boolean[]{false, true}) {
      HttpResponse<String> response = adminGet("/mysql/counts" + (exact ? "?exact=true" : ""));
      Assertions.assertEquals(200, response.statusCode(), response.body());
      JsonNode report = JsonMapper.STRICT_MAPPER.readTree(response.body());
      Assertions.assertEquals(exact, report.path("exactCounts").asBoolean());
      JsonNode log = null;
      for (JsonNode source : report.path("sources")) if (source.path("id").asText().equals("log")) log = source;
      Assertions.assertNotNull(log, response.body());
      Assertions.assertTrue(log.path("reachable").asBoolean(), response.body());
      Assertions.assertFalse(log.path("schema").asText().isEmpty(), response.body());
      Assertions.assertTrue(report.path("databases").size() > 0, response.body());
      for (JsonNode database : report.path("databases")) {
        long tableRows = 0;
        Assertions.assertEquals(database.path("tables").size(), database.path("tableCount").asInt());
        for (JsonNode table : database.path("tables")) {
          if (exact) {
            Assertions.assertTrue(table.path("rowsExact").isIntegralNumber() || table.has("countError"), table.toString());
            tableRows += table.path("rowsExact").asLong();
          } else {
            Assertions.assertTrue(table.path("rowsExact").isNull(), table.toString());
          }
          Assertions.assertEquals(table.path("dataBytes").asLong() + table.path("indexBytes").asLong(),
              table.path("totalBytes").asLong(), table.toString());
        }
        if (exact) Assertions.assertEquals(tableRows, database.path("rowsExact").asLong(), database.toString());
        else Assertions.assertTrue(database.path("rowsExact").isNull(), database.toString());
      }
    }
  }

  @Test
  public void authorizedDbShareUsesTheIsolatedDao() throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/logs/db-share"))
        .header("Authorization", adminUserAuthHeader)
        .GET()
        .build();

    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode result = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals(0, result.path("rowCount").asInt(), response.body());
    Assertions.assertEquals("test fixture", result.path("source").asText(), response.body());
    verify(LOG_QUERY_DAO, atLeastOnce())
        .dbTimeShare(any(Instant.class), any(Instant.class), anyInt(), anyInt());
  }

  /**
   * An identifier no store knows is an ordinary answer, not a failure.
   *
   * <p>These routes document "an identifier nothing knows returns an empty answer with 200", and the
   * folder, group and user diagnostics have always guarded their lookup that way. The artifact one
   * did not: it dereferenced the null the graph returned and answered 500, so asking about an
   * identifier that had been deleted looked like a broken monitor rather than an absent artifact.
   */
  @Test
  public void anUnknownArtifactIdentifierIsAnEmptyAnswerRatherThanAFailure() throws Exception {
    for (String route : new String[] {"templates", "template-elements", "template-fields", "template-instances"}) {
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/resources/" + route
              + "/" + URLEncoder.encode("https://repo.metadatacenter.orgx/templates/nothing-knows-this",
              StandardCharsets.UTF_8)))
          .header("Authorization", adminUserAuthHeader)
          .GET()
          .build();

      HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

      Assertions.assertEquals(200, response.statusCode(), route + ": " + response.body());
      Assertions.assertTrue(JsonMapper.STRICT_MAPPER.readTree(response.body()).isEmpty(),
          route + " should report nothing rather than a partial record: " + response.body());
    }
  }

  @Test
  public void threadDetailsReturnsDistinctDetailsForEachThread() throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/insight/thread-details"))
        .header("Authorization", adminUserAuthHeader)
        .GET()
        .build();
    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(200, response.statusCode());
    JsonNode threads = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertTrue(threads.size() > 1, "Expected details for more than one live thread");
    HashSet<Long> threadIds = new HashSet<>();
    threads.fields().forEachRemaining(entry -> {
      Assertions.assertEquals(entry.getKey(), entry.getValue().get("name").asText());
      threadIds.add(entry.getValue().get("id").asLong());
    });
    Assertions.assertTrue(threadIds.size() > 1, "Every thread entry reused the same detail map");
  }

  /**
   * An authorized health probe is an inter-service proxy request. A stopped target is a temporary
   * dependency outage, so the monitor must answer 503 rather than leaking the proxy's transport
   * exception through the generic 500 mapper.
   */
  @Test
  public void stoppedServiceHealthCheckIsServiceUnavailable() throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/healthcheck/artifact"))
        .header("Authorization", adminUserAuthHeader)
        .GET()
        .build();

    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(503, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
    Assertions.assertEquals("Downstream service is unavailable", error.path("message").asText(), response.body());
    Assertions.assertTrue(error.path("originalException").isMissingNode()
            || error.path("originalException").isNull(),
        "The response must not serialize the transport exception: " + response.body());
    Assertions.assertTrue(error.path("sourceException").isMissingNode()
            || error.path("sourceException").isNull(),
        "The response must not serialize the transport stack: " + response.body());
    Assertions.assertFalse(response.body().contains("127.0.0.1"),
        "The client-facing outage response must not expose the downstream URL: " + response.body());
  }

  /** A direct Redis read has the same sanitized dependency-outage contract as HTTP proxies. */
  @Test
  public void stoppedRedisQueueCountIsServiceUnavailable() throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/redis/queue-counts"))
        .header("Authorization", adminUserAuthHeader)
        .GET()
        .build();

    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(503, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
    Assertions.assertEquals("Redis is unavailable", error.path("message").asText(), response.body());
    Assertions.assertTrue(error.path("originalException").isMissingNode()
            || error.path("originalException").isNull(),
        "The response must not serialize the Redis exception: " + response.body());
    Assertions.assertTrue(error.path("sourceException").isMissingNode()
            || error.path("sourceException").isNull(),
        "The response must not serialize the Redis stack: " + response.body());
    Assertions.assertFalse(response.body().contains("127.0.0.1"),
        "The client-facing outage response must not expose the Redis endpoint: " + response.body());
  }

  @Test
  public void stoppedResourceCountsAreUnavailableRatherThanPartialOrZero() throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + "/resources/counts"))
        .header("Authorization", adminUserAuthHeader).GET().build();
    var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(503, response.statusCode(), response.body());
    var error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText());
    Assertions.assertFalse(error.has("mongo"), "An outage must not be a partial count report");
    Assertions.assertFalse(response.body().contains("127.0.0.1"));
  }

  /**
   * The health check proxy, the artifact diagnostics and the identifier lookup moved to the paths
   * the other servers' routes follow. The old paths are gone rather than kept as aliases, so an
   * administrator who is admitted to every route still finds nothing there.
   */
  @Test
  public void theRetiredDiagnosticPathsAnswerNotFound() throws Exception {
    String id = URLEncoder.encode("https://repo.metadatacenter.orgx/templates/nothing-knows-this",
        StandardCharsets.UTF_8);
    StringBuilder failures = new StringBuilder();
    for (String path : List.of("/health-check/artifact", "/health-check/monitor",
        "/command/resource-id-lookup?input=" + id,
        "/resource/templates?id=" + id, "/resource/template-elements?id=" + id,
        "/resource/template-fields?id=" + id, "/resource/template-instances?id=" + id,
        "/resource/folders?id=" + id, "/resource/users?id=" + id, "/resource/groups?id=" + id)) {
      int status = adminGet(path).statusCode();
      if (status != 404) {
        failures.append(path).append(": ").append(status).append('\n');
      }
    }
    Assertions.assertEquals(0, failures.length(), failures.toString());
  }

  /**
   * The proxy at /healthcheck/{server} sits beside the monitor's own /healthcheck, which every
   * server publishes. The bare path still runs the monitor's own checks rather than reaching the
   * proxy with an empty server name.
   */
  @Test
  public void theMonitorsOwnHealthCheckIsNotShadowedByTheProxy() throws Exception {
    HttpResponse<String> response = adminGet("/healthcheck");
    Assertions.assertTrue(response.statusCode() == 200 || response.statusCode() == 500,
        response.statusCode() + ": " + response.body());
    JsonNode report = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertTrue(report.has("deadlocks"),
        "Dropwizard's own checks should be in the monitor's report: " + response.body());
  }

  /**
   * The diagnostics take their identifier as a path segment beside /resources/counts and
   * /resources/lookup. Neither of those is read as an artifact kind, and an identifier that is a
   * full IRI reaches the route intact with its slashes percent-encoded.
   */
  @Test
  public void theResourceRoutesDoNotCaptureOneAnother() throws Exception {
    for (String path : List.of("/resources/counts", "/resources/counts/opensearch")) {
      HttpResponse<String> response = adminGet(path);
      Assertions.assertEquals(503, response.statusCode(), path + ": " + response.body());
    }
    JsonNode lookup = lookUp("https://repo.metadatacenter.orgx/templates/12345678-abcd-1234-abcd-123456789012");
    Assertions.assertTrue(lookup.path("success").asBoolean(), lookup.toString());
    HttpResponse<String> unknownKind = adminGet("/resources/widgets/"
        + URLEncoder.encode("https://repo.metadatacenter.orgx/widgets/x", StandardCharsets.UTF_8));
    Assertions.assertEquals(404, unknownKind.statusCode(), unknownKind.body());
  }

  /** Sends the endpoint's request with an Authorization header; records transport errors. */
  private int statusWithAuth(RouteSurface.Endpoint endpoint, String authHeader, StringBuilder failures) {
    try {
      HttpRequest.Builder builder = HttpRequest.newBuilder()
          // resolvedPath, not fullPath: the health check proxy declares /{server}, and an unsubstituted
          // template variable would not match the route.
          .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + RouteSurface.resolvedPath(endpoint)))
          .header("Authorization", authHeader);
      if (endpoint.verb.equals("POST") || endpoint.verb.equals("PUT")) {
        builder.header("Content-Type", RouteSurface.contentTypeFor(endpoint));
        builder.method(endpoint.verb, HttpRequest.BodyPublishers.ofString("{}"));
      } else {
        builder.method(endpoint.verb, HttpRequest.BodyPublishers.noBody());
      }
      HttpResponse<String> response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      return response.statusCode();
    } catch (Exception e) {
      failures.append(endpoint.key()).append(": request failed - ").append(e).append('\n');
      return -1;
    }
  }

}
