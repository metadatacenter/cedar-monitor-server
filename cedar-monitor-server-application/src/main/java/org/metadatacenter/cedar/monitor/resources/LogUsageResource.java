package org.metadatacenter.cedar.monitor.resources;

import com.codahale.metrics.annotation.Timed;
import io.dropwizard.hibernate.UnitOfWork;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.cedar.monitor.paging.LogPages.CypherStatPage;
import org.metadatacenter.cedar.monitor.paging.LogPages.EndpointStatPage;
import org.metadatacenter.cedar.monitor.paging.LogPages.UserStatPage;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.logging.agg.AggQueryResults.CypherStat;
import org.metadatacenter.server.logging.agg.AggQueryResults.EndpointStat;
import org.metadatacenter.server.logging.agg.AggQueryResults.Insights;
import org.metadatacenter.server.logging.agg.AggQueryResults.UserStat;
import org.metadatacenter.server.logging.dao.agg.AggregationQueryDAO;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.PagedQuery;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.metadatacenter.constant.CedarQueryParameters.QP_FROM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;
import static org.metadatacenter.constant.CedarQueryParameters.QP_TO;

/**
 * Read side of the log aggregation: date-range usage + pattern detection over the {@code agg_*} rollups
 * (the "Usage &amp; Patterns" internals page). All endpoints are {@code MONITOR_READ}-gated and
 * {@code @UnitOfWork} (a log-DB session for the DAO). A range is any [from,to) in UTC — the caller
 * (timezone selector in the UI) converts a local day/week to UTC bounds.
 */
@Path("/logs")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Log usage")
@SecurityRequirement(name = "api_key")
public class LogUsageResource extends AbstractMonitorResource {

  private static final int DEFAULT_LIMIT = 100;
  private static final int MAX_LIMIT = 500;
  private final AggregationQueryDAO dao;

  public LogUsageResource(CedarConfig cedarConfig, AggregationQueryDAO dao) {
    super(cedarConfig);
    this.dao = dao;
  }

  @GET
  @Timed
  @Path("/usage/summary")
  @UnitOfWork
  @Operation(summary = "Get request volume and latency totals for a time range",
      description = "The totals over the range beside the hourly series they were summed from. Both come "
          + "from the hourly rollups, so the newest hour appears only once the aggregator has closed it. "
          + "Requires the monitor read permission.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Totals and the hourly series behind them",
          content = @Content(schema = @Schema(ref = "#/components/schemas/LogUsageSummary"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A bound was not an ISO-8601 instant"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the monitor read permission"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The log database could not be read")
  })
  public Response summary(
      @Parameter(description = "Inclusive lower bound, as an ISO-8601 instant in UTC. Defaults to seven days "
          + "before the upper bound.", schema = @Schema(format = "date-time"))
      @QueryParam(QP_FROM) String from,
      @Parameter(description = "Exclusive upper bound, as an ISO-8601 instant in UTC. Defaults to now.",
          schema = @Schema(format = "date-time"))
      @QueryParam(QP_TO) String to) throws CedarException {
    authorize(buildRequestContext());
    Instant[] range = range(from, to);
    Map<String, Object> r = new HashMap<>();
    r.put("from", range[0].toString());
    r.put("to", range[1].toString());
    r.put("totals", dao.totals(range[0], range[1]));
    r.put("series", dao.volumeSeries(range[0], range[1]));
    return Response.ok().entity(r).build();
  }

  @GET
  @Timed
  @Path("/usage/endpoints")
  @UnitOfWork
  @Operation(summary = "Break a time range down by endpoint",
      description = "One row per component, handler class, handler method and HTTP method seen in the range, "
          + "busiest first. The percentiles come from the merged latency histogram of the covered hours; "
          + "`maxNanos` is the largest single handler duration any of them recorded. Requires the monitor "
          + "read permission.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A page of endpoints, busiest first",
          content = @Content(schema = @Schema(implementation = EndpointStatPage.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The limit or offset is out of range, or a bound was not an ISO-8601 instant"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the monitor read permission"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The log database could not be read")
  })
  public Response endpoints(
      @Parameter(description = "Inclusive lower bound, as an ISO-8601 instant in UTC. Defaults to seven days "
          + "before the upper bound.", schema = @Schema(format = "date-time"))
      @QueryParam(QP_FROM) String from,
      @Parameter(description = "Exclusive upper bound, as an ISO-8601 instant in UTC. Defaults to now.",
          schema = @Schema(format = "date-time"))
      @QueryParam(QP_TO) String to,
      @Parameter(description = "How many rows to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limit,
      @Parameter(description = "How many rows to skip. Defaults to 0.",
          schema = @Schema(minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offset) throws CedarException {
    authorize(buildRequestContext());
    Instant[] range = range(from, to);
    PagedQuery page = page(limit, offset);
    return Response.ok().entity(new EndpointStatPage(
        dao.endpointBreakdown(range[0], range[1], page.getLimit(), page.getOffset()),
        requestUrl(), dao.countEndpoints(range[0], range[1]), page.getLimit(), page.getOffset())).build();
  }

  @GET
  @Timed
  @Path("/usage/cypher")
  @UnitOfWork
  @Operation(summary = "Break a time range down by Cypher statement",
      description = "One row per distinct Neo4j statement executed in the range, identified by its operation "
          + "name and the hash of its text, most executed first. Each row carries how often the statement "
          + "ran and how long it took, plus a sample of its text from the query catalogue, truncated to two "
          + "thousand characters. This route reports statements CEDAR already ran. It does not accept or run "
          + "a query of its own. Requires the monitor read permission.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A page of distinct statements, most executed first",
          content = @Content(schema = @Schema(implementation = CypherStatPage.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The limit or offset is out of range, or a bound was not an ISO-8601 instant"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the monitor read permission"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The log database could not be read")
  })
  public Response cypher(
      @Parameter(description = "Inclusive lower bound, as an ISO-8601 instant in UTC. Defaults to seven days "
          + "before the upper bound.", schema = @Schema(format = "date-time"))
      @QueryParam(QP_FROM) String from,
      @Parameter(description = "Exclusive upper bound, as an ISO-8601 instant in UTC. Defaults to now.",
          schema = @Schema(format = "date-time"))
      @QueryParam(QP_TO) String to,
      @Parameter(description = "How many rows to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limit,
      @Parameter(description = "How many rows to skip. Defaults to 0.",
          schema = @Schema(minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offset) throws CedarException {
    authorize(buildRequestContext());
    Instant[] range = range(from, to);
    PagedQuery page = page(limit, offset);
    return Response.ok().entity(new CypherStatPage(
        dao.cypherBreakdown(range[0], range[1], page.getLimit(), page.getOffset()),
        requestUrl(), dao.countCypherStatements(range[0], range[1]), page.getLimit(), page.getOffset())).build();
  }

  @GET
  @Timed
  @Path("/usage/users")
  @UnitOfWork
  @Operation(summary = "Break a time range down by caller",
      description = "One row per user identifier, authentication source and API key hash seen in the range, "
          + "busiest first. A caller who used two keys appears once per key. Requires the monitor read "
          + "permission.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A page of callers, busiest first",
          content = @Content(schema = @Schema(implementation = UserStatPage.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The limit or offset is out of range, or a bound was not an ISO-8601 instant"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the monitor read permission"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The log database could not be read")
  })
  public Response users(
      @Parameter(description = "Inclusive lower bound, as an ISO-8601 instant in UTC. Defaults to seven days "
          + "before the upper bound.", schema = @Schema(format = "date-time"))
      @QueryParam(QP_FROM) String from,
      @Parameter(description = "Exclusive upper bound, as an ISO-8601 instant in UTC. Defaults to now.",
          schema = @Schema(format = "date-time"))
      @QueryParam(QP_TO) String to,
      @Parameter(description = "How many rows to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limit,
      @Parameter(description = "How many rows to skip. Defaults to 0.",
          schema = @Schema(minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offset) throws CedarException {
    authorize(buildRequestContext());
    Instant[] range = range(from, to);
    PagedQuery page = page(limit, offset);
    return Response.ok().entity(new UserStatPage(
        dao.userBreakdown(range[0], range[1], page.getLimit(), page.getOffset()),
        requestUrl(), dao.countUsers(range[0], range[1]), page.getLimit(), page.getOffset())).build();
  }

  /** Pattern detection: computed in Java from the breakdowns (they are tiny). */
  @GET
  @Timed
  @Path("/usage/insights")
  @UnitOfWork
  @Operation(summary = "Get the notable patterns in a time range",
      description = "Four short lists drawn from the same breakdowns the other usage routes serve, each cut "
          + "to five entries. Slow Cypher ranks the 95th percentile weighted by how often the statement ran, "
          + "so a slow statement nobody calls does not crowd out a common one. Slow endpoints ranks the 95th "
          + "percentile alone. Heaviest users are the busiest callers. Error hotspots rank the error rate "
          + "among endpoints with at least twenty requests, below which a rate says little. Requires the "
          + "monitor read permission.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The four pattern lists for the range",
          content = @Content(schema = @Schema(implementation = Insights.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A bound was not an ISO-8601 instant"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the monitor read permission"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The log database could not be read")
  })
  public Response insights(
      @Parameter(description = "Inclusive lower bound, as an ISO-8601 instant in UTC. Defaults to seven days "
          + "before the upper bound.", schema = @Schema(format = "date-time"))
      @QueryParam(QP_FROM) String from,
      @Parameter(description = "Exclusive upper bound, as an ISO-8601 instant in UTC. Defaults to now.",
          schema = @Schema(format = "date-time"))
      @QueryParam(QP_TO) String to) throws CedarException {
    authorize(buildRequestContext());
    Instant[] range = range(from, to);
    List<CypherStat> cy = dao.cypherBreakdown(range[0], range[1], 100);
    List<EndpointStat> ep = dao.endpointBreakdown(range[0], range[1], 200);
    List<UserStat> users = dao.userBreakdown(range[0], range[1], 20);

    List<CypherStat> slowCypher = cy.stream()
        .sorted(Comparator.comparingDouble(
            (CypherStat c) -> c.p95Nanos() * Math.log(Math.max(2, c.execCount()))).reversed())
        .limit(5).toList();
    List<EndpointStat> slowEndpoints = ep.stream()
        .sorted(Comparator.comparingLong(EndpointStat::p95Nanos).reversed())
        .limit(5).toList();
    List<UserStat> heaviest = users.stream().limit(5).toList();
    List<EndpointStat> errorHotspots = ep.stream()
        .filter(e -> e.reqCount() >= 20)
        .sorted(Comparator.comparingDouble((EndpointStat e) -> (double) e.errorCount() / e.reqCount()).reversed())
        .limit(5).toList();

    return Response.ok().entity(new Insights(slowCypher, slowEndpoints, heaviest, errorHotspots)).build();
  }

  // ---- helpers -----------------------------------------------------------------------------------

  /**
   * Authorize, and record the request against the CALLING endpoint.
   *
   * {@code CedarMicroserviceResource.buildRequestContext()} attributes the log row to
   * {@code Thread.currentThread().getStackTrace()[2]} — its immediate caller — so building the context
   * inside a shared private helper logged every endpoint of this class under that helper's name.
   * Every board that groups by handler lost per-endpoint resolution as a result. The context is now
   * built in the endpoint method and passed in.
   */
  private void authorize(CedarRequestContext c) throws CedarException {
    c.must(c.user()).have(CedarPermission.MONITOR_READ);
  }

  private PagedQuery page(Optional<Integer> limit, Optional<Integer> offset) throws CedarException {
    PagedQuery page = new PagedQuery(DEFAULT_LIMIT, MAX_LIMIT).limit(limit).offset(offset)
        .queryParameters(uriInfo.getQueryParameters());
    page.validate();
    return page;
  }

  private String requestUrl() {
    return uriInfo.getRequestUri().toString();
  }

  /** Parse from/to ISO-8601 instants; default to the last 7 days. */
  private static Instant[] range(String from, String to) throws CedarBadRequestException {
    try {
      Instant toI = to == null || to.isBlank() ? Instant.now() : Instant.parse(to);
      Instant fromI = from == null || from.isBlank() ? toI.minus(7, ChronoUnit.DAYS) : Instant.parse(from);
      return new Instant[]{fromI, toI};
    } catch (DateTimeParseException e) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .message("from/to must be ISO-8601 instants (e.g. 2026-07-31T12:00:00Z): " + e.getParsedString()));
    }
  }
}
