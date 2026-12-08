package org.metadatacenter.cedar.monitor.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.config.CacheServerPersistent;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import static org.metadatacenter.server.queue.util.QueueService.*;

@Path("/redis")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Queues")
@SecurityRequirement(name = "api_key")
public class RedisQueueCountsResource extends AbstractMonitorResource {

  private static final Logger log = LoggerFactory.getLogger(RedisQueueCountsResource.class);

  public RedisQueueCountsResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @GET
  @Timed
  @Path("/queue-counts")
  @Operation(summary = "Get the depth of each work queue",
      description = "Report how many items are waiting in each of CEDAR's Redis queues: search permissions, application logs and instance cloning. A queue that keeps growing is the sign that whatever drains it has stopped. The application log queue is capped, and two counters report how many messages its ceilings refused.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A count per queue",
          content = @Content(schema = @Schema(ref = "#/components/schemas/QueueDepths"))),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the monitor read permission"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response queueCounts() throws CedarException {

    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.MONITOR_READ);

    Map<String, Object> r = new HashMap<>();

    CacheServerPersistent cacheConfig = cedarConfig.getCacheConfig().getPersistent();
    try (JedisPool pool = new JedisPool(new JedisPoolConfig(), cacheConfig.getConnection().getHost(),
        cacheConfig.getConnection().getPort(), cacheConfig.getConnection().getTimeout());
         Jedis blockingQueue = pool.getResource()) {
      for (String queueId : List.of(SEARCH_PERMISSION_QUEUE_ID, APP_LOG_QUEUE_ID, CLONE_INSTANCES_QUEUE_ID)) {
        String queueName = cacheConfig.getQueueName(queueId);
        // Pending is what the page has always shown. The other two answer questions the runbook
        // otherwise sends an operator to redis-cli for: processing = 1 with an old message is how a
        // wedged permission cascade looks, and a non-zero dead-letter depth is now reported by the
        // worker's health check rather than gating it, so this is where it has to be visible.
        // Redis names the lists with hyphens; the response keeps the camelCase this API uses.
        r.put(queueId, blockingQueue.llen(queueName));
        r.put(queueId + "Processing", blockingQueue.llen(queueName + PROCESSING_SUFFIX));
        r.put(queueId + "DeadLetter", blockingQueue.llen(queueName + DEAD_LETTER_SUFFIX));
      }
      // Only the application log is capped. Its counters sit in Redis beside the queue, so every
      // service's refusals add up here; a counter that was never created reads as zero.
      String appLogQueueName = cacheConfig.getQueueName(APP_LOG_QUEUE_ID);
      r.put(APP_LOG_QUEUE_ID + "Shed", counter(blockingQueue, appLogQueueName + SHED_SUFFIX));
      r.put(APP_LOG_QUEUE_ID + "DeadLetterShed", counter(blockingQueue, appLogQueueName + DEAD_LETTER_SHED_SUFFIX));
    }

    return Response.ok().entity(r).build();
  }

  private static long counter(Jedis jedis, String key) {
    String value = jedis.get(key);
    return value == null ? 0 : Long.parseLong(value);
  }

}
