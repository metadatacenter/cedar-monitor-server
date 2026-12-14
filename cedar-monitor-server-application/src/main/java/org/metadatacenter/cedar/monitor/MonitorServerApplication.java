package org.metadatacenter.cedar.monitor;

import org.jspecify.annotations.Nullable;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import org.metadatacenter.cedar.monitor.resources.*;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceIndexResource;
import org.metadatacenter.cedar.util.dw.CedarHibernateBundle;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceApplication;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.ServerName;
import org.metadatacenter.server.logging.dao.ApplicationCypherLogDAO;
import org.metadatacenter.server.logging.dao.ApplicationRequestLogDAO;
import org.metadatacenter.server.logging.dao.agg.AggregationQueryDAO;
import org.metadatacenter.server.logging.dao.agg.LogExplorerDAO;
import org.metadatacenter.server.logging.dao.query.LogQueryDAO;
import org.metadatacenter.server.logging.dbmodel.ApplicationCypherLog;
import org.metadatacenter.server.logging.dbmodel.ApplicationRequestLog;
import org.metadatacenter.server.logging.dbmodel.ApplicationLogReceipt;
import org.metadatacenter.server.logging.dbmodel.agg.AggCypherHourly;
import org.metadatacenter.server.logging.dbmodel.agg.AggCypherOutlier;
import org.metadatacenter.server.logging.dbmodel.agg.AggCypherQueryCatalog;
import org.metadatacenter.server.logging.dbmodel.agg.AggRequestHourly;
import org.metadatacenter.server.logging.dbmodel.agg.AggRequestOutlier;
import org.metadatacenter.server.logging.dbmodel.agg.AggRequestUserHourly;
import org.metadatacenter.server.logging.dbmodel.agg.LogAggregationState;
import org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService;
import org.metadatacenter.server.search.util.IndexUtils;

public class MonitorServerApplication extends CedarMicroserviceApplication<MonitorServerConfiguration> {

  // Built in initializeWithBootstrap and initializeApp, which Dropwizard runs before runApp reads them.
  private @Nullable CedarHibernateBundle<MonitorServerConfiguration> hibernate;
  private @Nullable ApplicationRequestLogDAO requestLogDAO;
  private @Nullable ApplicationCypherLogDAO cypherLogDAO;
  private @Nullable AggregationQueryDAO aggregationQueryDAO;
  private @Nullable LogExplorerDAO logExplorerDAO;
  private @Nullable LogQueryDAO logQueryDAO;

  /** A service an earlier initialization step builds, or a failure naming the step that did not run. */
  private static <T> T built(@Nullable T service, String name, String step) {
    if (service == null) {
      throw new IllegalStateException("The monitor's " + name + " is built in " + step + ", which runs first");
    }
    return service;
  }

  public static void main(String[] args) throws Exception {
    new MonitorServerApplication().run(args);
  }

  @Override
  protected ServerName getServerName() {
    return ServerName.MONITOR;
  }

  @Override
  protected void initializeWithBootstrap(Bootstrap<MonitorServerConfiguration> bootstrap, CedarConfig cedarConfig) {
    hibernate = new CedarHibernateBundle<>(
        cedarConfig.getDBLoggingConfig(),
        ApplicationRequestLog.class, new Class[]{
        ApplicationCypherLog.class,
        ApplicationLogReceipt.class,
        AggRequestHourly.class,
        AggCypherHourly.class,
        AggRequestUserHourly.class,
        AggCypherQueryCatalog.class,
        AggRequestOutlier.class,
        AggCypherOutlier.class,
        LogAggregationState.class,
    }
    );
    bootstrap.addBundle(hibernate);
  }

  @Override
  public void initializeApp() {
    CedarHibernateBundle<MonitorServerConfiguration> hibernate =
        built(this.hibernate, "Hibernate bundle", "initializeWithBootstrap");

    requestLogDAO = new ApplicationRequestLogDAO(hibernate.getSessionFactory());
    cypherLogDAO = new ApplicationCypherLogDAO(hibernate.getSessionFactory());
    aggregationQueryDAO = new AggregationQueryDAO(hibernate.getSessionFactory());
    logExplorerDAO = new LogExplorerDAO(hibernate.getSessionFactory());
    logQueryDAO = createLogQueryDAO();

    IndexUtils indexUtils = new IndexUtils(cedarConfig);
    NodeSearchingService nodeSearchingService = indexUtils.getNodeSearchingService();

    ResourceInfoUser.injectServices(userService, nodeSearchingService);
    ResourceInfoGroup.injectServices(nodeSearchingService);
    ResourceInfoFolder.injectServices(nodeSearchingService);
    ResourceInfoArtifact.injectServices(nodeSearchingService);


  }

  /**
   * Factory seam for tests whose concern is the HTTP/authorization contract rather than analytics
   * over the logging database. Production always receives the Hibernate-backed DAO.
   */
  protected LogQueryDAO createLogQueryDAO() {
    return new LogQueryDAO(built(hibernate, "Hibernate bundle", "initializeWithBootstrap").getSessionFactory());
  }

  @Override
  public void runApp(MonitorServerConfiguration configuration, Environment environment) {
    String step = "initializeApp";
    AggregationQueryDAO aggregationQueryDAO = built(this.aggregationQueryDAO, "aggregation query DAO", step);
    LogExplorerDAO logExplorerDAO = built(this.logExplorerDAO, "log explorer DAO", step);
    LogQueryDAO logQueryDAO = built(this.logQueryDAO, "log query DAO", step);

    final CedarMicroserviceIndexResource index =
        new CedarMicroserviceIndexResource(cedarConfig, getServerName());
    environment.jersey().register(index);


    final ResourceInfoUser resourceInfoUser = new ResourceInfoUser(cedarConfig);
    environment.jersey().register(resourceInfoUser);

    final ResourceInfoGroup resourceInfoGroup = new ResourceInfoGroup(cedarConfig);
    environment.jersey().register(resourceInfoGroup);

    final ResourceInfoFolder info = new ResourceInfoFolder(cedarConfig);
    environment.jersey().register(info);

    // One resource serves all four artifact kinds; each keeps its own path and OpenAPI entry.
    final ResourceInfoArtifact resourceInfoArtifact = new ResourceInfoArtifact(cedarConfig);
    environment.jersey().register(resourceInfoArtifact);

    final RedisQueueCountsResource redisQueueCounts = new RedisQueueCountsResource(cedarConfig);
    environment.jersey().register(redisQueueCounts);

    final SearchIndexResource searchIndexResource = new SearchIndexResource(cedarConfig);
    environment.jersey().register(searchIndexResource);
    environment.jersey().register(new TerminologyReportResource(cedarConfig));
    environment.jersey().register(new ReleaseImpactResource(cedarConfig, configuration));
    environment.jersey().register(new JobsResource(cedarConfig));

    final ResourceCountsResource resourceCounts = new ResourceCountsResource(cedarConfig);
    environment.jersey().register(resourceCounts);

    final ResourceCountsOpenSearchResource resourceCountsOpenSearch = new ResourceCountsOpenSearchResource(cedarConfig);
    environment.jersey().register(resourceCountsOpenSearch);

    final MySqlCountsResource mySqlCounts = new MySqlCountsResource(cedarConfig);
    environment.jersey().register(mySqlCounts);

    final HealthChecksResource healthChecksResource = new HealthChecksResource(cedarConfig);
    environment.jersey().register(healthChecksResource);

    final ServerReportResource serverReportResource = new ServerReportResource(cedarConfig);
    environment.jersey().register(serverReportResource);

    final HostReportResource hostReportResource = new HostReportResource(cedarConfig);
    environment.jersey().register(hostReportResource);

    final EnvironmentModelResource environmentModelResource = new EnvironmentModelResource(cedarConfig);
    environment.jersey().register(environmentModelResource);

    final CommandResource commandResource = new CommandResource(cedarConfig);
    environment.jersey().register(commandResource);

    final LogUsageResource logUsageResource = new LogUsageResource(cedarConfig, aggregationQueryDAO);
    environment.jersey().register(logUsageResource);

    final LogExplorerResource logExplorerResource = new LogExplorerResource(cedarConfig, logExplorerDAO);
    environment.jersey().register(logExplorerResource);

    final LogQueryResource logQueryResource = new LogQueryResource(cedarConfig, logQueryDAO);
    environment.jersey().register(logQueryResource);

    final WorkerLagResource workerLagResource = new WorkerLagResource(cedarConfig, logQueryDAO);
    environment.jersey().register(workerLagResource);

  }
}
