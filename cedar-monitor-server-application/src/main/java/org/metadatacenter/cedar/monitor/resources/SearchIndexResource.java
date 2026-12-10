package org.metadatacenter.cedar.monitor.resources;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.model.ServerName;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

/**
 * Starting a search index rebuild. {@link JobsResource} relays its progress.
 *
 * <p>A full rebuild takes hours, and until now the only way to start one was a shell on the
 * application server running {@code cedarat}, after which the only account of its progress was in the
 * resource server's log. Both halves of that are why this exists: somewhere to start it from, and
 * somewhere to watch it.
 *
 * <p><b>This route grants nothing.</b> Reading the Monitor needs {@code MONITOR_READ}, which is what
 * gets a user to this page at all; starting a rebuild is refused here by anyone without it, and then
 * refused again by the resource server, which is the only thing that decides. The proxy forwards the
 * caller's own credential, so the answer comes from the same {@code SEARCH_INDEX_REINDEX} check the
 * command has always required — the Monitor cannot start a rebuild on behalf of a user who could not
 * have started one themselves.
 */
@Path("/command")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Search index")
@SecurityRequirement(name = "api_key")
public class SearchIndexResource extends AbstractMonitorResource {

  private static final String REGENERATE_PATH = "command/regenerate-search-index";

  /**
   * Default body sent to the resource server when the caller omits the body or {@code force}.
   *
   * <p>Unforced, the command first compares every identifier in the graph against every identifier in
   * the index to decide whether a rebuild is needed — itself a long job — and then usually declines.
   * Someone who has opened this page and pressed the button has already decided, though a caller may
   * still pass {@code {"force": false}} explicitly.
   */
  private static final String FORCE_BODY = "{\"force\":true}";

  public SearchIndexResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @Schema(name = "ForceRequest", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
      description = "Force or not.")
  public static final class ForceRequest {
    @Schema(description = "Force the regeneration, or not")
    public @Nullable Boolean force;
  }

  @POST
  @Timed
  @Path("/regenerate-search-index")
  @Operation(summary = "Start a full search index rebuild",
      description = "Queue a rebuild of the search index and answer with the job, and a Location naming it "
          + "under /jobs, which this server relays. The rebuild "
          + "runs for as long as the repository requires — hours, on a large one — while search "
          + "continues against the existing index. Requires the search reindex permission, which the "
          + "resource server checks against the caller's own credential; the Monitor adds no authority "
          + "of its own.")
  @RequestBody(description = "Optional force flag matching the resource server's command body; defaults to {\"force\": true}.",
      required = false,
      content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ForceRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "202", description = "The rebuild was queued",
          content = @Content(schema = @Schema(ref = "#/components/schemas/JobStatus")),
          headers = @Header(name = "Location", description = "Where to poll this job's status.",
              schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Malformed request body"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller may not rebuild the search index"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A rebuild is already running"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response regenerate() throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.MONITOR_READ);

    String forwardBody = FORCE_BODY;
    if (c.request().getRequestBody().asJson() != null) {
      JsonNode body = c.request().getRequestBody().mustHaveOnly("force").requireJson();
      if (!body.isObject()) {
        return CedarResponse.badRequest().message("The request body must be a JSON object").build();
      }
      if (body.has("force")) {
        if (!body.get("force").isBoolean()) {
          return CedarResponse.badRequest().message("'force' must be a boolean").parameter("force", body.get("force").asText()).build();
        }
        forwardBody = "{\"force\":" + body.get("force").asBoolean() + "}";
      }
    }

    return proxyPostToServer(ServerName.RESOURCE.getName(), REGENERATE_PATH, forwardBody, c);
  }
}
