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
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.UserServiceSession;
import org.metadatacenter.server.neo4j.proxy.Neo4JProxies;
import org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService;
import org.metadatacenter.server.security.KeycloakUtilInfo;
import org.metadatacenter.server.security.KeycloakUtils;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarGroupExtract;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.server.service.UserService;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

@Path("/resources")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Diagnostics")
@SecurityRequirement(name = "api_key")
public class ResourceInfoUser extends AbstractMonitorResource {

  private static final Logger log = LoggerFactory.getLogger(ResourceInfoUser.class);

  private static @Nullable UserService userService;
  private static @Nullable NodeSearchingService nodeSearchingService;

  public ResourceInfoUser(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  public static void injectServices(UserService userService, NodeSearchingService nodeSearchingService) {
    ResourceInfoUser.userService = userService;
    ResourceInfoUser.nodeSearchingService = nodeSearchingService;
  }

  private static NodeSearchingService searchService() {
    return injected(nodeSearchingService, "ResourceInfoUser's search service");
  }

  @GET
  @Timed
  @Path("/users/{" + PP_ID + "}")
  @Operation(summary = "Get everything CEDAR knows about a user",
      description = "Gather what each store holds about one user into a single answer: the workspace graph's record of it, the counts it can reach in each store, its group memberships, and the Keycloak account behind it. "
          + "Written for diagnosis rather than for an application: the point is to see the stores "
          + "side by side, since a user that behaves oddly usually has one store disagreeing with "
          + "another. OpenSearch or Keycloak failing to answer leaves its value null and says why under the "
          + "section's `unavailable`, rather than failing the request. The graph holds the subject itself, so "
          + "without it the answer is a 503. An identifier nothing knows returns an empty answer with 200.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "What each store holds about the user",
          content = @Content(schema = @Schema(ref = "#/components/schemas/UserDiagnosticReport"))),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the monitor read permission"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The graph, which holds the subject itself, could not be read"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getUserInfo(
      @Parameter(description = "Identifier of the user to report on, percent-encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {

    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.MONITOR_READ);

    Map<String, Object> r = new HashMap<>();

    CedarUserId uid = CedarUserId.build(id);

    UserServiceSession userSession = dataServices.getUserServiceSession(c);
    Neo4JProxies proxies = dataServices.getProxies();

    CedarUser cedarUser = injected(userService, "ResourceInfoUser's user service").findUser(uid);
    if (cedarUser != null) {
      readUserInfo(r, uid, cedarUser, proxies, userSession);
    }

    return Response.ok().entity(r).build();
  }

  private void readUserInfo(Map<String, Object> r, CedarUserId uid, CedarUser cedarUser, Neo4JProxies proxies,
                            UserServiceSession userSession) {
    r.put("resourceType", CedarResourceType.USER);
    r.put("cedarUser", cedarUser);

    Map<String, Object> neo4j = new HashMap<>();
    r.put("neo4j", neo4j);

    Map<String, Object> neo4jExtra = new HashMap<>();
    neo4j.put("extra", neo4jExtra);

    FolderServerUser folderServeUser = userSession.getUser(uid);
    neo4j.put("user", folderServeUser);

    Map<String, Object> counts1 = new HashMap<>();
    counts1.put("field", getAccessibleSearchIndexDocumentCount(proxies, CedarResourceType.FIELD, cedarUser));
    counts1.put("valueConstraint", getAccessibleSearchIndexDocumentCount(proxies, CedarResourceType.VALUE_CONSTRAINT, cedarUser));
    counts1.put("element", getAccessibleSearchIndexDocumentCount(proxies, CedarResourceType.ELEMENT, cedarUser));
    counts1.put("template", getAccessibleSearchIndexDocumentCount(proxies, CedarResourceType.TEMPLATE, cedarUser));
    counts1.put("templateInstance", getAccessibleSearchIndexDocumentCount(proxies, CedarResourceType.INSTANCE,
        cedarUser));
    counts1.put("folder", getAccessibleSearchIndexDocumentCount(proxies, CedarResourceType.FOLDER, cedarUser));

    neo4jExtra.put("accessibleCount", counts1);

    List<FolderServerGroup> groupsOfMemberUser = proxies.group().findGroupsOfMemberUser(uid);
    List<FolderServerGroup> groupsOfAdministratorUser = proxies.group().findGroupsOfAdministratorUser(uid);

    List<CedarGroupExtract> memberGroups = new ArrayList<>();
    for (FolderServerGroup g : groupsOfMemberUser) {
      memberGroups.add(new CedarGroupExtract(g.getId(), g.getName()));
    }

    List<CedarGroupExtract> adminGroups = new ArrayList<>();
    for (FolderServerGroup g : groupsOfAdministratorUser) {
      adminGroups.add(new CedarGroupExtract(g.getId(), g.getName()));
    }

    neo4jExtra.put("groupsWithMembership", memberGroups);
    neo4jExtra.put("groupsWithAdministrator", adminGroups);

    Map<String, Object> opensearch = new HashMap<>();
    r.put("opensearch", opensearch);

    Map<String, Object> counts2 = new HashMap<>();
    counts2.put("field", getAccessibleSearchIndexDocumentCount(CedarResourceType.FIELD, cedarUser, ResourceRole.VIEWER, opensearch));
    counts2.put("valueConstraint", getAccessibleSearchIndexDocumentCount(CedarResourceType.VALUE_CONSTRAINT, cedarUser, ResourceRole.VIEWER, opensearch));
    counts2.put("element", getAccessibleSearchIndexDocumentCount(CedarResourceType.ELEMENT, cedarUser, ResourceRole.VIEWER, opensearch));
    counts2.put("template", getAccessibleSearchIndexDocumentCount(CedarResourceType.TEMPLATE, cedarUser, ResourceRole.VIEWER, opensearch));
    counts2.put("templateInstance", getAccessibleSearchIndexDocumentCount(CedarResourceType.INSTANCE, cedarUser, ResourceRole.VIEWER, opensearch));
    counts2.put("folder", getAccessibleSearchIndexDocumentCount(CedarResourceType.FOLDER, cedarUser, ResourceRole.VIEWER, opensearch));

    opensearch.put("viewerCount", counts2);

    Map<String, Object> counts3 = new HashMap<>();
    counts3.put("field", getAccessibleSearchIndexDocumentCount(CedarResourceType.FIELD, cedarUser, ResourceRole.EDITOR, opensearch));
    counts3.put("valueConstraint", getAccessibleSearchIndexDocumentCount(CedarResourceType.VALUE_CONSTRAINT, cedarUser, ResourceRole.EDITOR, opensearch));
    counts3.put("element", getAccessibleSearchIndexDocumentCount(CedarResourceType.ELEMENT, cedarUser, ResourceRole.EDITOR, opensearch));
    counts3.put("template", getAccessibleSearchIndexDocumentCount(CedarResourceType.TEMPLATE, cedarUser, ResourceRole.EDITOR, opensearch));
    counts3.put("templateInstance", getAccessibleSearchIndexDocumentCount(CedarResourceType.INSTANCE, cedarUser, ResourceRole.EDITOR, opensearch));
    counts3.put("folder", getAccessibleSearchIndexDocumentCount(CedarResourceType.FOLDER, cedarUser, ResourceRole.EDITOR, opensearch));

    opensearch.put("editorCount", counts3);

    Map<String, Object> counts4 = new HashMap<>();
    counts4.put("field", getAccessibleSearchIndexDocumentCount(CedarResourceType.FIELD, cedarUser, ResourceRole.MANAGER, opensearch));
    counts4.put("valueConstraint", getAccessibleSearchIndexDocumentCount(CedarResourceType.VALUE_CONSTRAINT, cedarUser, ResourceRole.MANAGER, opensearch));
    counts4.put("element", getAccessibleSearchIndexDocumentCount(CedarResourceType.ELEMENT, cedarUser, ResourceRole.MANAGER, opensearch));
    counts4.put("template", getAccessibleSearchIndexDocumentCount(CedarResourceType.TEMPLATE, cedarUser, ResourceRole.MANAGER, opensearch));
    counts4.put("templateInstance", getAccessibleSearchIndexDocumentCount(CedarResourceType.INSTANCE, cedarUser, ResourceRole.MANAGER, opensearch));
    counts4.put("folder", getAccessibleSearchIndexDocumentCount(CedarResourceType.FOLDER, cedarUser, ResourceRole.MANAGER, opensearch));

    opensearch.put("managerCount", counts4);


    Map<String, Object> keycloak = new HashMap<>();
    r.put("keycloak", keycloak);
    keycloak.put("user", readStore(keycloak, "Keycloak", () -> keycloakUser(uid)));
  }

  private UserRepresentation keycloakUser(CedarUserId uid) {
    KeycloakUtilInfo kcInfo = KeycloakUtils.initKeycloak(cedarConfig);
    try (Keycloak kc = KeycloakUtils.buildKeycloak(kcInfo)) {
      String userUUID = linkedDataUtil.getUUID(uid.getId(), CedarResourceType.USER);
      UserResource userResource = kc.realm(kcInfo.getKeycloakRealmName()).users().get(userUUID);
      UserRepresentation userRepresentation = userResource.toRepresentation();
      List<String> realmRoles = new ArrayList<>();
      for (RoleRepresentation rr : userResource.roles().realmLevel().listEffective()) {
        realmRoles.add(rr.getName());
      }
      userRepresentation.setRealmRoles(realmRoles);
      return userRepresentation;
    }
  }

  /** A count the index holds for the user at a role, or -1, with the reason recorded, where it can not say. */
  private long getAccessibleSearchIndexDocumentCount(CedarResourceType resourceType, CedarUser cedarUser,
                                                     ResourceRole role, Map<String, Object> opensearch) {
    List<String> resourceTypes = new ArrayList<>();
    resourceTypes.add(resourceType.getValue());
    Long count = readStore(opensearch, "OpenSearch",
        () -> searchService().searchAccessibleResourceCountByUser(resourceTypes, role, cedarUser));
    return count == null ? -1 : count;
  }

  private long getAccessibleSearchIndexDocumentCount(Neo4JProxies proxies, CedarResourceType resourceType,
                                                     CedarUser cedarUser) {
    List<CedarResourceType> resourceTypes = new ArrayList<>();
    resourceTypes.add(resourceType);
    return proxies.resource().viewAllFilteredCount(resourceTypes, ResourceVersionFilter.ALL,
        ResourcePublicationStatusFilter.ALL, cedarUser);
  }

}
