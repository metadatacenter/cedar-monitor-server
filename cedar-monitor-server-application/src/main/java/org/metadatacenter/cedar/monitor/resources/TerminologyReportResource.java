package org.metadatacenter.cedar.monitor.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.model.ServerName;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static org.metadatacenter.constant.CedarPathParameters.PP_ACRONYM;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

@Path("/terminology-report")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Terminology report")
@SecurityRequirement(name = "api_key")
public class TerminologyReportResource extends AbstractMonitorResource {
  public TerminologyReportResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  private CedarRequestContext authorize() throws CedarException {
    CedarRequestContext context = buildRequestContext();
    context.must(context.user()).be(LoggedIn);
    context.must(context.user()).have(CedarPermission.MONITOR_READ);
    return context;
  }

  @GET
  @Timed
  @Operation(summary = "Read local catalog, routing, index and file measurements cached for up to five minutes")
  @ApiResponse(responseCode = "200", description = "Local terminology data",
      content = @Content(schema = @Schema(ref = "#/components/schemas/TerminologyReport")))
  @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "403", description = "Requires monitor read permission", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "503", description = "Local store unavailable", content = @Content(schema = @Schema(implementation = CedarError.class)))
  public Response terminologyReport() throws CedarException {
    CedarRequestContext context = authorize();
    return proxyToServer(ServerName.TERMINOLOGY.getName(), "terminology-report", context);
  }

  @GET
  @Timed
  @Path("/{acronym}")
  @Operation(summary = "Read retained snapshots and recorded ingestion events for one local source")
  @ApiResponse(responseCode = "200", description = "Local terminology data",
      content = @Content(schema = @Schema(ref = "#/components/schemas/TerminologyHistory")))
  @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "403", description = "Requires monitor read permission", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "404", description = "Unknown source", content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "503", description = "Local store unavailable", content = @Content(schema = @Schema(implementation = CedarError.class)))
  public Response terminologyHistory(
      @Parameter(description = "Local source acronym", required = true) @PathParam(PP_ACRONYM) String acronym) throws CedarException {
    CedarRequestContext context = authorize();
    if (acronym.equals(".") || acronym.equals("..")) return CedarResponse.notFound().build();
    String segment = URLEncoder.encode(acronym, StandardCharsets.UTF_8).replace("+", "%20");
    return proxyToServer(ServerName.TERMINOLOGY.getName(), "terminology-report/" + segment, context);
  }
}
