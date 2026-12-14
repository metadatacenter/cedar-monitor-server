package org.metadatacenter.cedar.monitor.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.cedar.monitor.MonitorServerConfiguration;
import org.metadatacenter.cedar.monitor.ReleaseImpactReport;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

@Path("/release-impact")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Terminology report")
@SecurityRequirement(name = "api_key")
public final class ReleaseImpactResource extends AbstractMonitorResource {
  private final MonitorServerConfiguration settings;

  public ReleaseImpactResource(CedarConfig cedarConfig, MonitorServerConfiguration settings) {
    super(cedarConfig);
    this.settings = settings;
  }

  @GET
  @Timed
  @Operation(summary = "Read a reviewed template release simulation as the designated administrator")
  @ApiResponse(responseCode = "200", description = "Structural impact. Counts are absent for sparse cohorts.",
      content = @Content(schema = @Schema(implementation = ReleaseImpactReport.View.class)))
  @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "403", description = "Administrator access required", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "204", description = "No report available", content = @Content)
  public Response report() throws CedarException {
    var context = buildRequestContext();
    context.must(context.user()).be(LoggedIn);
    context.must(context.user()).have(CedarPermission.MONITOR_READ);
    context.must(context.user()).have(CedarPermission.USER_UPDATE);
    String admin = settings.releaseImpactAdministrator;
    if (admin.isBlank()) return privateResponse(Response.noContent().build());
    if (!admin.equals(context.requireCedarUser().getId())) {
      return privateResponse(CedarResponse.forbidden().build());
    }
    var view = ReleaseImpactReport.read(settings.releaseImpactFile, settings.releaseImpactSha256);
    return privateResponse(view == null ? Response.noContent().build() : Response.ok(view).build());
  }

  private static Response privateResponse(Response response) {
    return Response.fromResponse(response).header("Cache-Control", "private, no-store")
        .header("Vary", "Authorization").build();
  }
}
