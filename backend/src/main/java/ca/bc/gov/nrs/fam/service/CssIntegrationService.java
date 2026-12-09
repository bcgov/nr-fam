package ca.bc.gov.nrs.fam.service;

import ca.bc.gov.nrs.fam.configuration.FamProperties;
import ca.bc.gov.nrs.fam.constants.EmailSendingStatus;
import ca.bc.gov.nrs.fam.constants.AdminRoleAuthGroup;
import ca.bc.gov.nrs.fam.constants.ApiInstanceEnv;
import ca.bc.gov.nrs.fam.constants.ErrorCode;
import ca.bc.gov.nrs.fam.constants.FamAdminRole;
import ca.bc.gov.nrs.fam.dto.FamForestClientStatusDto;
import ca.bc.gov.nrs.fam.dto.FamForestClientDto;
import ca.bc.gov.nrs.fam.constants.FamConstants;
import ca.bc.gov.nrs.fam.dto.CssAdministratorAppointRequest;
import ca.bc.gov.nrs.fam.dto.CssAdministratorRowDto;
import ca.bc.gov.nrs.fam.dto.CssApplicationOptionDto;
import ca.bc.gov.nrs.fam.dto.CssDelegatedAdminRequest;
import ca.bc.gov.nrs.fam.dto.CssIntegrationDto;
import ca.bc.gov.nrs.fam.dto.CssRoleBulkCreateResultDto;
import ca.bc.gov.nrs.fam.dto.CssRoleCreateRequest;
import ca.bc.gov.nrs.fam.dto.CssRoleBulkUpdateResultDto;
import ca.bc.gov.nrs.fam.dto.CssRoleUpdateRequest;
import ca.bc.gov.nrs.fam.dto.CssRoleDeleteResultDto;
import ca.bc.gov.nrs.fam.dto.CssRoleDto;
import ca.bc.gov.nrs.fam.dto.CssRoleMemberCountDto;
import ca.bc.gov.nrs.fam.dto.CssRoleManagementApplicationDto;
import ca.bc.gov.nrs.fam.dto.CssRoleNaming;
import ca.bc.gov.nrs.fam.dto.CssScopeSelection;
import ca.bc.gov.nrs.fam.dto.ScopeDto;
import ca.bc.gov.nrs.fam.dto.CssRoleOptionDto;
import ca.bc.gov.nrs.fam.dto.CssUserRoleAssignmentRequest;
import ca.bc.gov.nrs.fam.dto.CssUserRoleAssignmentResult;
import ca.bc.gov.nrs.fam.dto.CssUserRoleRevokeRequest;
import ca.bc.gov.nrs.fam.dto.CssUserRoleRowDto;
import ca.bc.gov.nrs.fam.exception.FamHttpException;
import ca.bc.gov.nrs.fam.exception.UpstreamException;
import ca.bc.gov.nrs.fam.integration.CssApiService;
import ca.bc.gov.nrs.fam.security.AuthorizationService;
import ca.bc.gov.nrs.fam.security.Requester;
import ca.bc.gov.nrs.fam.security.TargetOrganizationGuard;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Applications, roles and role assignments sourced from CSS rather than from the
 * FAM tables.
 *
 * <p>Port of {@code router_css_integration.py}.
 *
 * <p>Two costs are inherent to the CSS API and worth knowing about:
 *
 * <ul>
 *   <li>Listing roles needs one extra request per composite role, to read its
 *       children.
 *   <li>Listing assignments needs one request per role, because CSS exposes
 *       assignments only as "the users holding this role". Since scope-specific
 *       roles are created on demand and never removed, that count grows with
 *       every distinct scope value ever granted.
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CssIntegrationService {

  /**
   * The most scoped roles one grant or delegation may create.
   *
   * <p>Compound scopes multiply: ten districts and twenty clients is two hundred
   * CSS roles, each a create and an assign. Fifty is generous for real use and
   * still fails fast on a mistake.
   */
  private static final int MAX_SCOPE_COMBINATIONS = 50;

  /**
   * Above this many roles, the per-role fan-out is logged as a warning. Not a
   * limit - nothing is truncated - but the read is linear in role count and
   * roles accumulate permanently, so it is worth surfacing before it hurts.
   */
  private static final int FAN_OUT_WARN_THRESHOLD = 100;

  /**
   * How many role-membership reads one listing keeps in flight at once.
   *
   * <p>One at a time, an integration with a few hundred scoped roles took longer
   * than the browser would wait, so the table never loaded. All at once, one
   * page load becomes hundreds of simultaneous requests against a shared CSS.
   *
   * <p>Sixteen, up from eight: with {@link RoleMembershipCache} in front, this
   * fan-out runs in full only on a cold listing - the first after a deploy, or
   * after an application has gone unvisited past the cache's max-stale - and
   * that is the one somebody is waiting on.
   */
  private static final int ROLE_READ_CONCURRENCY = 16;

  private final CssApiService cssApiService;
  private final PermissionAuditWriteService auditWriteService;
  private final AuthorizationService authorizationService;
  private final FamProperties famProperties;
  private final AccessGrantedEmailService accessGrantedEmailService;
  private final AdminAppointedEmailService adminAppointedEmailService;
  private final AssignmentVisibilityService assignmentVisibilityService;
  private final TargetOrganizationGuard targetOrganizationGuard;
  private final ca.bc.gov.nrs.fam.integration.ForestClientIntegrationService
      forestClientIntegrationService;
  private final ApiInstanceEnvResolver apiInstanceEnvResolver;
  private final CssNameSnapshot cssNameSnapshot;
  private final RoleMembershipCache roleMembershipCache;

  /**
   * Applications available to administer, one per integration/environment pair.
   *
   * <p>The CSS API account is team scoped, so this is every integration the team
   * owns. It says nothing about which of them a given requester may administer;
   * that is decided from the requester's own token.
   */
  public List<CssApplicationOptionDto> getApplications() {
    Integer ownIntegrationId = configuredOwnIntegrationId();

    List<CssApplicationOptionDto> options = cssApiService.getIntegrations().stream()
        .flatMap(integration -> integration.environments().stream()
            .map(environment -> new CssApplicationOptionDto(
                integration.id(),
                environment,
                integration.projectName(),
                "%s (%s)".formatted(integration.projectName(),
                    environment.toUpperCase(java.util.Locale.ROOT)),
                integration.status(),
                isOwnIntegration(integration.id(), ownIntegrationId))))
        .toList();

    log.debug("Returning {} application option(s) from CSS integrations.", options.size());
    return options;
  }

  /**
   * The applications whose roles this caller may define.
   *
   * <p>Not the same list as {@link #getApplications}, which the controller
   * filters by who may manage <em>access</em>. A DevOps administrator manages no
   * access at all, so that list is empty for them - which is correct for the
   * permissions screens and useless for this one.
   *
   * <p>FAM's own integration is left out: its roles are FAM's administrative
   * tiers, and they are not defined from that screen - the service refuses it
   * anyway, so offering it would be offering a dead end.
   */
  public List<CssRoleManagementApplicationDto> getApplicationsForRoleManagement(
      Requester requester) {

    List<CssApplicationOptionDto> all = getApplications();

    // Every environment each integration has, before the caller's own authority
    // narrows the list - the question "may they do all of them" cannot be asked
    // of the narrowed one.
    Map<Integer, List<String>> environmentsByIntegration = all.stream()
        .collect(Collectors.groupingBy(
            CssApplicationOptionDto::integrationId,
            Collectors.mapping(CssApplicationOptionDto::environment, Collectors.toList())));

    return all.stream()
        .filter(app -> !app.famApplication())
        .filter(app -> requester.canManageRoles(app.integrationId(), app.environment()))
        .map(app -> new CssRoleManagementApplicationDto(
            app.integrationId(),
            app.environment(),
            app.description(),
            environmentsByIntegration
                .getOrDefault(app.integrationId(), List.of())
                .stream()
                .allMatch(environment ->
                    requester.canManageRoles(app.integrationId(), environment))))
        .toList();
  }

  /**
   * The selectable roles of one integration and environment.
   *
   * <p>A role is selectable when nothing else composes it - when it sits at the
   * top of its chain. That is what makes "Submitter (SLR)" a row while the
   * {@code FREP_EDITOR} it wraps is not, without relying on a naming convention.
   *
   * <p>Scope type is resolved by walking the whole chain for marker roles, so a
   * role is district scoped even when the marker is a grandchild rather than a
   * direct child.
   */
  public List<CssRoleOptionDto> getRoles(int integrationId, String environment) {
    List<CssRoleDto> roles = cssApiService.getRoles(integrationId, environment);

    // On FAM's own integration, the roles recording who administers every other
    // application are not roles anybody grants here - see
    // #administersAnotherApplication. Offering them let an administrator be
    // appointed from the ordinary grant screen, bypassing the guards on the
    // screens that exist for it, and let one be delegated a role that is itself
    // a delegation. FAM_ADMIN is kept: granting it is how a FAM administrator is
    // made.
    //
    // Dropped before the composite fan-out below, so they cost no requests
    // either.
    if (isOwnIntegration(integrationId, configuredOwnIntegrationId())) {
      roles = roles.stream()
          .filter(role -> !administersAnotherApplication(role.name()))
          .toList();
    }

    Map<String, String> displayNames = sidecarText(roles, CssRoleNaming::parseLabel);
    Map<String, String> descriptions = sidecarText(roles, CssRoleNaming::parseDescription);

    // Children are only fetched for composite roles: GET /roles already reports
    // which roles are composite, so a leaf needs no second call.
    Map<String, List<String>> composites = new HashMap<>();
    for (CssRoleDto role : roles) {
      composites.put(role.name(), role.composite()
          ? cssApiService.getRoleComposites(integrationId, environment, role.name())
          : List.of());
    }

    // A role composed by something else is an implementation detail of that
    // something else, not a row of its own.
    Set<String> composedByOthers = composites.values().stream()
        .flatMap(List::stream).collect(java.util.stream.Collectors.toSet());

    List<CssRoleOptionDto> options = new ArrayList<>();
    for (CssRoleDto role : roles) {
      if (CssRoleNaming.MARKERS.contains(role.name())
          || CssRoleNaming.isSidecarRole(role.name())
          || composedByOthers.contains(role.name())
          // A per-scope role, generated by a grant rather than defined by
          // anybody: REPT_VIEWERS_DISTRICT-DFN_FOREST_CLIENT-00002046 is what
          // granting REPT_VIEWERS for that pair created. They accumulate one
          // per scope value ever granted, so left in they crowd out the roles
          // that were actually defined - and offering one on the grant screen
          // would let somebody pick a scope that is already baked into the
          // name.
          //
          // Safe to key on parsing alone: a role code FAM will create cannot
          // contain "-" (see ROLE_CODE_PATTERN), so a name that parses to a
          // scope was generated, never authored.
          || CssRoleNaming.parse(role.name()).isScoped()) {
        continue;
      }

      List<String> chain = descendants(role.name(), composites);

      // The machine role beneath the display role: the first descendant that is
      // not a scope marker.
      String roleCode = chain.stream()
          .filter(name -> !CssRoleNaming.MARKERS.contains(name))
          .findFirst().orElse(null);

      options.add(new CssRoleOptionDto(
          role.name(),
          displayNames.get(role.name()),
          descriptions.get(role.name()),
          roleCode,
          role.composite(),
          chain,
          chain.contains(CssRoleNaming.MARKER_DISTRICT),
          chain.contains(CssRoleNaming.MARKER_REGION),
          chain.contains(CssRoleNaming.MARKER_FOREST_CLIENT),
          null,
          null,
          null));
    }

    log.debug("Returning {} selectable role(s) of {} CSS role(s) for integration {} ({}).",
        options.size(), roles.size(), integrationId, environment);
    return options;
  }

  /**
   * The selectable roles, narrowed to what one caller may actually grant.
   *
   * <p>A delegated administrator is delegated concrete role names with the scope
   * in them - {@code FREP_EDITOR_DISTRICT-DCC}. Two things follow, and the role
   * picker got both wrong: they should see only the roles they hold a delegation
   * for, and for each one only the districts and clients that delegation names.
   *
   * <p>Neither is a security boundary. {@code requireGrantableRoles} refuses a
   * grant outside the delegation whatever the screen offered - it compares the
   * scoped role name a grant would assign, so a delegation for one district has
   * never authorised another. What was wrong is that the form offered roles and
   * scopes that were certain to be refused, with nothing on screen saying why.
   *
   * <p>Unchanged for the other tiers: a FAM or application administrator holds no
   * delegations and may grant everything, so nothing is filtered and every
   * grantable list is null.
   */
  public List<CssRoleOptionDto> getGrantableRoles(
      int integrationId, String environment, Requester requester) {

    List<CssRoleOptionDto> options = getRoles(integrationId, environment);

    boolean delegated = requester != null
        && requester.tierFor(integrationId, environment)
            .filter(tier -> tier == AdminRoleAuthGroup.DELEGATED_ADMIN)
            .isPresent();

    if (!delegated) {
      return options;
    }

    // Base role name -> the scopes every delegation for it names, merged. A
    // person delegated the same role for two districts holds two delegations.
    Map<String, Set<String>> districts = new LinkedHashMap<>();
    Map<String, Set<String>> regions = new LinkedHashMap<>();
    Map<String, Set<String>> clients = new LinkedHashMap<>();

    for (String delegation : requester.delegatedRolesFor(integrationId, environment)) {
      CssRoleNaming.ScopedRoleName parsed = CssRoleNaming.parse(delegation);
      String base = parsed.baseRoleName().toUpperCase(Locale.ROOT);

      districts.computeIfAbsent(base, key -> new LinkedHashSet<>());
      regions.computeIfAbsent(base, key -> new LinkedHashSet<>());
      clients.computeIfAbsent(base, key -> new LinkedHashSet<>());

      for (CssRoleNaming.Scope scope : parsed.scopes()) {
        if (CssRoleNaming.SCOPE_DISTRICT.equals(scope.type())) {
          districts.get(base).add(scope.value());
        } else if (CssRoleNaming.SCOPE_REGION.equals(scope.type())) {
          regions.get(base).add(scope.value());
        } else if (CssRoleNaming.SCOPE_FOREST_CLIENT.equals(scope.type())) {
          clients.get(base).add(scope.value());
        }
      }
    }

    // Every organisation any of these delegations names, resolved in one call.
    // Per role it would be one request each, for a handful of numbers that the
    // whole screen needs at once.
    Map<String, FamForestClientDto> resolved = resolveGrantableClients(
        clients.values().stream().flatMap(Set::stream).distinct().toList(),
        environment);

    return options.stream()
        .filter(option -> districts.containsKey(option.name().toUpperCase(Locale.ROOT)))
        .map(option -> {
          String base = option.name().toUpperCase(Locale.ROOT);
          return new CssRoleOptionDto(
              option.name(), option.displayName(), option.description(),
              option.roleCode(), option.composite(), option.composites(),
              option.roleTypeDistrict(), option.roleTypeRegion(), option.roleTypeClient(),
              // Only for the dimension the role actually uses. A district list
              // on a role granted per client would narrow a picker that is
              // never shown, and read as a restriction that does not exist.
              option.roleTypeDistrict() ? List.copyOf(districts.get(base)) : null,
              option.roleTypeRegion() ? List.copyOf(regions.get(base)) : null,
              option.roleTypeClient()
                  ? clients.get(base).stream()
                      .map(resolved::get)
                      .filter(java.util.Objects::nonNull)
                      .toList()
                  : null);
        })
        .toList();
  }

  /**
   * Names for the organisations a delegation covers, active ones only.
   *
   * <p>A failure here is deliberately not fatal: the roles still list, the
   * restricted picker is simply empty, and the delegated administrator is told
   * they have no organisation to choose rather than being shown a stack trace.
   * They could not have granted one while the Forest Client API was down in any
   * case - the grant path resolves it too.
   */
  private Map<String, FamForestClientDto> resolveGrantableClients(
      List<String> numbers, String environment) {

    if (numbers.isEmpty()) {
      return Map.of();
    }

    Map<String, FamForestClientDto> byNumber = new LinkedHashMap<>();
    try {
      for (Map<String, Object> found : forestClientIntegrationService.search(
          numbers, numbers.size(), apiInstanceEnvResolver.resolve(environment), true)) {

        String number = String.valueOf(found.get("clientNumber"));
        String status = String.valueOf(found.get("clientStatusCode"));
        if (!FamConstants.FOREST_CLIENT_STATUS_CODE_ACTIVE.equals(status)) {
          continue;
        }
        Object name = found.get("clientName");
        byNumber.put(number, new FamForestClientDto(
            name == null ? null : String.valueOf(name),
            number,
            FamForestClientStatusDto.fromApiStatusCode(status)));
      }
    } catch (RuntimeException e) {
      log.warn("Could not resolve the organisations a delegation covers: {}",
          e.getMessage());
    }
    return byNumber;
  }

  /** Numbers per Forest Client request: each is a repeated query parameter. */
  private static final int CLIENT_NAME_BATCH_SIZE = 100;

  /**
   * Names for every organisation a listing's scopes mention, whatever their
   * status.
   *
   * <p>Unlike {@link #resolveGrantableClients}, inactive clients are kept: this
   * names what somebody already holds, and a grant against a since-deactivated
   * client is still a grant worth reading.
   *
   * <p>Batched, so a listing costs a request per hundred distinct clients rather
   * than one per row. A failure is not fatal: the rows list with their numbers
   * alone, which is how they read before names were shown at all.
   */
  private Map<String, String> resolveClientNames(
      Collection<CssRoleNaming.ScopedRoleName> roles, String environment) {

    List<String> numbers = roles.stream()
        .flatMap(role -> role.scopes().stream())
        .filter(scope -> CssRoleNaming.SCOPE_FOREST_CLIENT.equals(scope.type()))
        .map(CssRoleNaming.Scope::value)
        .distinct()
        .toList();

    if (numbers.isEmpty()) {
      return Map.of();
    }

    Map<String, String> byNumber = new HashMap<>();
    try {
      ApiInstanceEnv instance = apiInstanceEnvResolver.resolve(environment);
      for (int from = 0; from < numbers.size(); from += CLIENT_NAME_BATCH_SIZE) {
        List<String> batch =
            numbers.subList(from, Math.min(from + CLIENT_NAME_BATCH_SIZE, numbers.size()));
        for (Map<String, Object> found
            : forestClientIntegrationService.search(batch, batch.size(), instance, true)) {
          Object name = found.get("clientName");
          if (name != null) {
            byNumber.put(String.valueOf(found.get("clientNumber")), String.valueOf(name));
          }
        }
      }
    } catch (RuntimeException e) {
      log.warn("Could not resolve organisation names for a listing: {}", e.getMessage());
    }
    return byNumber;
  }

  /** A role's scopes as rows carry them, organisations named where known. */
  private static List<ScopeDto> scopesOf(
      CssRoleNaming.ScopedRoleName role, Map<String, String> clientNames) {
    return role.scopes().stream()
        .map(scope -> CssRoleNaming.SCOPE_FOREST_CLIENT.equals(scope.type())
            ? new ScopeDto(scope.type(), scope.value(), clientNames.get(scope.value()))
            : ScopeDto.of(scope))
        .toList();
  }

  /**
   * Role code to sidecar text, read off a role listing.
   *
   * <p>Takes the parser so the same walk serves both sidecars - display names
   * ({@code FAM:LABEL}) and descriptions ({@code FAM:DESC}). Shared by the role
   * picker and the assignment listing so the two cannot name the same role
   * differently. Neither pays for it: both already hold the full role list, and
   * the sidecars are entries in it.
   */
  private static Map<String, String> sidecarText(
      List<CssRoleDto> roles,
      java.util.function.Function<String, Optional<CssRoleNaming.RoleLabel>> parser) {

    Map<String, String> text = new HashMap<>();
    for (CssRoleDto role : roles) {
      parser.apply(role.name())
          .ifPresent(label -> text.put(label.roleCode(), label.text()));
    }
    return text;
  }

  /**
   * Every descendant of a role, depth first.
   *
   * <p>{@code visited} guards against a cyclic definition: CSS does not prevent
   * one, and without the guard a cycle would recurse until the stack gives out.
   */
  private static List<String> descendants(String roleName, Map<String, List<String>> composites) {
    List<String> out = new ArrayList<>();
    collect(roleName, composites, new HashSet<>(), out);
    return out;
  }

  private static void collect(
      String roleName, Map<String, List<String>> composites,
      Set<String> visited, List<String> out) {

    if (!visited.add(roleName)) {
      return;
    }
    for (String child : composites.getOrDefault(roleName, List.of())) {
      out.add(child);
      collect(child, composites, visited, out);
    }
  }

  /**
   * Define a new role on an integration.
   *
   * <p>Three CSS roles can be involved, because a CSS role holds nothing but a
   * name:
   *
   * <pre>
   * FREP_ADMINISTRATOR                                  the role; its name is the code
   * └── HAS_DISTRICT_ROLE                               composite child, when scoped
   * FAM:LABEL:FREP_ADMINISTRATOR:FREP Administrator     sidecar, holds the description
   * </pre>
   *
   * <p>The scope marker is created if the integration has never used one. It is
   * attached as a composite child, which is how {@link #getRoles} recognises the
   * scope - and how roles configured by hand before this screen existed were
   * already shaped, so both are read the same way.
   *
   * <p><b>Cleaned up on failure.</b> Half a role - one with no description, or a
   * scoped role missing its marker - would be indistinguishable from one somebody
   * meant to create, and there is no way to finish it from the screen because the
   * code is already taken. So anything created here is removed again if a later
   * step fails. Only roles this call created are removed: a marker that already
   * existed belongs to other roles, and deleting it would silently unscope them.
   *
   * @return the new role as the picker will see it
   */
  /**
   * FAM does not manage its own roles through the role screens.
   *
   * <p>Its integration holds {@code FAM_ADMIN} and the {@code APP_ADMIN_...} and
   * {@code DELEGATED_ADMIN_...} roles FAM generates as it appoints
   * administrators. Nothing there is an application role: creating one would put
   * a role in FAM's namespace that FAM never reads, and deleting
   * {@code APP_ADMIN_22264_PROD} would strip every administrator of that
   * application at once, with no screen anywhere saying that is what happened.
   *
   * <p>The picker hides FAM for the same reason, but that only shapes what is
   * offered. This is what makes it true - the endpoints take an integration id
   * from the caller.
   */
  private void refuseSelfRoleManagement(int integrationId) {
    if (isOwnIntegration(integrationId, configuredOwnIntegrationId())) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_OPERATION,
          "FAM's own roles are not managed here. They are created and removed by "
              + "appointing and removing administrators.");
    }
  }

  public CssRoleOptionDto createRole(
      int integrationId, String environment, CssRoleCreateRequest request, Requester requester) {

    refuseSelfRoleManagement(integrationId);
    RoleDefinition definition = validate(request);

    requireRoleAbsent(integrationId, environment, definition.roleCode());
    createArtifacts(integrationId, environment, definition);

    // After the role exists, and reflecting what was actually created. CSS keeps
    // no history of role definitions, so this row is the only record of who
    // introduced it. A failure here is not swallowed - see storeRoleCreated.
    auditWriteService.storeRoleCreated(requester, integrationId, environment,
        definition.roleCode(), definition.displayName(), definition.description(),
        definition.scopeTypes());

    return definition.asOption();
  }

  /**
   * Define the same role in every environment the integration has.
   *
   * <p>A role is a per-environment thing in CSS, so an application that runs in
   * dev, test and prod needs it defined three times. Doing that a screen at a
   * time invites the environments to drift - a typo in one, or a description
   * that does not match.
   *
   * <p><b>Every environment is checked before any is written.</b> Creating what
   * fits and reporting the rest would leave the code taken in some environments
   * and free in others, which cannot be corrected from this screen: creating
   * again fails on the environments that already have it. So a code in use
   * anywhere refuses the whole request and nothing is written.
   *
   * <p>Should a later environment fail anyway - upstream trouble rather than a
   * name clash - the environments already written are rolled back, for the same
   * reason. Nobody can hold a role created seconds ago, so removing it takes no
   * access away. The audit is written only once every environment has succeeded,
   * so it never records a creation that was undone.
   *
   * <p>The environment list comes from the integration rather than being assumed
   * to be dev/test/prod: an integration with only dev and test gets two, and
   * asking CSS for an environment it does not have would fail the request.
   */
  public CssRoleBulkCreateResultDto createRoleInAllEnvironments(
      int integrationId, CssRoleCreateRequest request, Requester requester) {

    refuseSelfRoleManagement(integrationId);
    RoleDefinition definition = validate(request);

    List<String> environments = cssApiService.getIntegrations().stream()
        .filter(integration -> integration.id() != null && integration.id() == integrationId)
        .findFirst()
        .map(CssIntegrationDto::environments)
        .orElseThrow(() -> FamHttpException.notFound(ErrorCode.INVALID_APPLICATION_ID,
            "No CSS integration %d.".formatted(integrationId)));

    if (environments.isEmpty()) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_OPERATION,
          "Integration %d has no environments to create the role in.".formatted(integrationId));
    }

    /*
        Authorised here rather than in the controller, because only here are the
        environments known - the endpoint names none, which is the point of it.

        Every environment, not any: this writes to all of them, so holding DEV
        alone must not create the role in PROD. A DevOps administrator appointed
        for each environment the integration has may do it in one call; one who
        holds some of them creates the role an environment at a time, which is
        exactly the authority they were given.

        A FAM administrator passes every check, as everywhere else.
    */
    for (String environment : environments) {
      authorizationService.requireRoleManagement(requester, integrationId, environment);
    }

    List<String> taken = environments.stream()
        .filter(environment -> roleExists(integrationId, environment, definition.roleCode()))
        .toList();

    if (!taken.isEmpty()) {
      throw FamHttpException.conflict(ErrorCode.INVALID_OPERATION,
          "A role named %s already exists in %s. Nothing was created."
              .formatted(definition.roleCode(), String.join(", ", taken)));
    }

    Map<String, List<String>> createdByEnvironment = new LinkedHashMap<>();
    try {
      for (String environment : environments) {
        createdByEnvironment.put(
            environment, createArtifacts(integrationId, environment, definition));
      }
    } catch (RuntimeException e) {
      createdByEnvironment.forEach(
          (environment, names) -> rollback(integrationId, environment, names));
      throw e;
    }

    // Only now, so a rolled-back attempt leaves no audit claiming it happened.
    for (String environment : environments) {
      auditWriteService.storeRoleCreated(requester, integrationId, environment,
          definition.roleCode(), definition.displayName(), definition.description(),
          definition.scopeTypes());
    }

    log.info("Created CSS role {} ({}) on integration {} in {}, scope {}.",
        definition.roleCode(), definition.displayName(), integrationId,
        String.join(", ", environments),
        describeScopes(definition.scopeTypes()));

    return new CssRoleBulkCreateResultDto(
        definition.roleCode(), definition.displayName(), environments, definition.asOption());
  }

  /** A validated, normalised role definition. */
  /** Scopes as one readable phrase for a log line, e.g. "DISTRICT, FOREST_CLIENT". */
  private static String describeScopes(List<String> scopeTypes) {
    return scopeTypes.isEmpty() ? "none" : String.join(", ", scopeTypes);
  }

  private record RoleDefinition(
      String roleCode, String displayName, String description, List<String> scopeTypes) {

    CssRoleOptionDto asOption() {
      return new CssRoleOptionDto(
          roleCode, displayName, description, null,
          !scopeTypes.isEmpty(),
          CssRoleNaming.markersFor(scopeTypes),
          scopeTypes.contains(CssRoleNaming.SCOPE_DISTRICT),
          scopeTypes.contains(CssRoleNaming.SCOPE_REGION),
          scopeTypes.contains(CssRoleNaming.SCOPE_FOREST_CLIENT),
          // The role has just been created by somebody who may grant it
          // everywhere; nothing narrows it.
          null,
          null,
          null);
    }
  }

  /** Normalises and checks the request, independently of any environment. */
  private RoleDefinition validate(CssRoleCreateRequest request) {
    String roleCode = request.roleCode().trim().toUpperCase(java.util.Locale.ROOT);
    String displayName = request.roleName().trim();
    String description = request.description() == null ? null : request.description().trim();

    List<String> scopeTypes = CssRoleNaming.canonicalise(request.scopeTypes());

    if (!CssRoleNaming.isValidRoleCode(roleCode)) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER,
          "A role code must start with a letter and contain only letters, digits and "
              + "underscores, e.g. FREP_ADMINISTRATOR.");
    }
    if (CssRoleNaming.MARKERS.contains(roleCode)) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER,
          "%s is reserved: it is how FAM marks a role as scoped.".formatted(roleCode));
    }

    return new RoleDefinition(roleCode, displayName, description, scopeTypes);
  }

  private boolean roleExists(int integrationId, String environment, String roleCode) {
    return cssApiService.getRoles(integrationId, environment).stream()
        .anyMatch(role -> roleCode.equals(role.name()));
  }

  private void requireRoleAbsent(int integrationId, String environment, String roleCode) {
    if (roleExists(integrationId, environment, roleCode)) {
      // Refused rather than treated as an edit. The role may already be granted
      // to people, and silently redefining what they hold is not what "create"
      // should do.
      throw FamHttpException.conflict(ErrorCode.INVALID_OPERATION,
          "A role named %s already exists in this application.".formatted(roleCode));
    }
  }

  /**
   * Creates the role, its scope marker and its sidecar in one environment.
   *
   * <p>Writes no audit: the caller decides when the change is complete enough to
   * record, which is not the same moment when several environments are involved.
   *
   * @return the CSS roles this call created, for the caller to undo if needed
   */
  private List<String> createArtifacts(
      int integrationId, String environment, RoleDefinition definition) {

    Set<String> existing = cssApiService.getRoles(integrationId, environment).stream()
        .map(CssRoleDto::name).collect(java.util.stream.Collectors.toCollection(HashSet::new));

    String labelRole =
        CssRoleNaming.buildLabelRoleName(definition.roleCode(), definition.displayName());
    // Absent when no description was given: a role whose name says enough gets
    // no second sidecar rather than an empty one.
    String descriptionRole = definition.description() == null || definition.description().isBlank()
        ? null
        : CssRoleNaming.buildDescriptionRoleName(definition.roleCode(), definition.description());
    List<String> created = new ArrayList<>();

    try {
      cssApiService.createRole(integrationId, environment, definition.roleCode());
      created.add(definition.roleCode());

      for (String marker : CssRoleNaming.markersFor(definition.scopeTypes())) {
        if (!existing.contains(marker)
            && cssApiService.createRole(integrationId, environment, marker)) {
          created.add(marker);
        }
        cssApiService.addRoleComposites(
            integrationId, environment, definition.roleCode(), List.of(marker));
      }

      if (!existing.contains(labelRole)
          && cssApiService.createRole(integrationId, environment, labelRole)) {
        created.add(labelRole);
      }

      if (descriptionRole != null && !existing.contains(descriptionRole)
          && cssApiService.createRole(integrationId, environment, descriptionRole)) {
        created.add(descriptionRole);
      }

    } catch (RuntimeException e) {
      rollback(integrationId, environment, created);
      throw e;
    }

    log.info("Created CSS role {} ({}) on integration {} ({}), scope {}.",
        definition.roleCode(), definition.displayName(), integrationId, environment,
        describeScopes(definition.scopeTypes()));

    return created;
  }

  /**
   * Change a role's name and description, leaving its code alone.
   *
   * <p><b>Safe by construction.</b> The text lives on two sidecar roles -
   * {@code FAM:LABEL:<CODE>:<name>} and {@code FAM:DESC:<CODE>:<description>} -
   * which are assigned to nobody and composed into nothing. Replacing them does
   * not touch the role people hold, any role derived from it, or anybody's
   * token. That is the reason the text was put on sidecars in the first place.
   *
   * <p><b>Swapped, not edited.</b> CSS can only create and delete a role's name,
   * so the new sidecars are created first and the old ones deleted after. Two
   * label sidecars for one code would make the displayed name a matter of which
   * CSS lists last, so a failure part-way is undone - see
   * {@link #applySidecarSwap}.
   *
   * <p>One environment. Roles are defined per environment in CSS, and the same
   * code may carry different text in each; {@link #updateRoleInAllEnvironments}
   * changes them together.
   *
   * @return the role as the picker will now see it
   */
  public CssRoleOptionDto updateRole(
      int integrationId, String environment, String roleCode,
      CssRoleUpdateRequest request, Requester requester) {

    refuseSelfRoleManagement(integrationId);
    RoleText text = validateRoleText(roleCode, request);

    SidecarSwap swap = planSidecarSwap(integrationId, environment, roleCode, text)
        .orElseThrow(() -> FamHttpException.notFound(ErrorCode.INVALID_OPERATION,
            "No role named %s exists in this application.".formatted(roleCode)));

    if (swap.unchanged()) {
      // Nothing changed. No write, and no audit row for a change that did not happen.
      return requireRoleOption(integrationId, environment, roleCode);
    }

    applySidecarSwap(integrationId, swap);
    recordRename(integrationId, swap, text, requester);
    return requireRoleOption(integrationId, environment, roleCode);
  }

  /**
   * Change a role's name and description in every environment the application has.
   *
   * <p>The counterpart of {@link #createRoleInAllEnvironments}, and held to the
   * same rules:
   *
   * <ul>
   *   <li><b>Authority over every environment.</b> This writes to all of them, so
   *       holding DEV alone must not rename the role in PROD.</li>
   *   <li><b>Everything checked before anything is written.</b> A code missing
   *       from one environment refuses the whole request, naming where - renaming
   *       what fits would leave the environments disagreeing about what the role
   *       is called, which is the drift this option exists to prevent.</li>
   *   <li><b>All or nothing.</b> Should a later environment fail anyway, the ones
   *       already renamed are put back, and the audit is written only once every
   *       environment has succeeded.</li>
   * </ul>
   *
   * <p>An environment whose text already matches is left alone and gets no audit
   * row, so bringing one stray environment into line records one change, not three.
   */
  public CssRoleBulkUpdateResultDto updateRoleInAllEnvironments(
      int integrationId, String roleCode, CssRoleUpdateRequest request, Requester requester) {

    refuseSelfRoleManagement(integrationId);
    RoleText text = validateRoleText(roleCode, request);
    List<String> environments = environmentsOf(integrationId);

    // Authorised here, not in the controller: only here are the environments known.
    for (String environment : environments) {
      authorizationService.requireRoleManagement(requester, integrationId, environment);
    }

    Map<String, SidecarSwap> swaps = new LinkedHashMap<>();
    List<String> missing = new ArrayList<>();
    for (String environment : environments) {
      planSidecarSwap(integrationId, environment, roleCode, text).ifPresentOrElse(
          swap -> swaps.put(environment, swap),
          () -> missing.add(environment));
    }
    if (!missing.isEmpty()) {
      throw FamHttpException.conflict(ErrorCode.INVALID_OPERATION,
          ("There is no role named %s in %s, so it cannot be renamed in every environment. "
              + "Nothing was changed.").formatted(roleCode, String.join(", ", missing)));
    }

    List<String> updated = new ArrayList<>();
    List<String> unchanged = new ArrayList<>();
    Map<String, SwapResult> applied = new LinkedHashMap<>();
    for (SidecarSwap swap : swaps.values()) {
      if (swap.unchanged()) {
        unchanged.add(swap.environment());
        continue;
      }
      try {
        applied.put(swap.environment(), applySidecarSwap(integrationId, swap));
        updated.add(swap.environment());
      } catch (FamHttpException e) {
        // This environment undid itself; put back the ones before it.
        applied.forEach((environment, result) ->
            undoSidecarSwap(integrationId, environment, result.created(), result.deleted()));
        throw FamHttpException.internalError(ErrorCode.UNKNOWN_STATE,
            ("The role could not be renamed in %s, so every environment has been left as "
                + "it was. Try again in a moment.").formatted(swap.environment()));
      }
    }

    // Only now, so a rolled-back attempt leaves no audit claiming it happened.
    for (String environment : updated) {
      recordRename(integrationId, swaps.get(environment), text, requester);
    }

    return new CssRoleBulkUpdateResultDto(roleCode, text.displayName(), updated, unchanged);
  }

  /** The integration's environments, as CSS lists them. */
  private List<String> environmentsOf(int integrationId) {
    List<String> environments = cssApiService.getIntegrations().stream()
        .filter(integration -> integration.id() != null && integration.id() == integrationId)
        .findFirst()
        .map(CssIntegrationDto::environments)
        .orElseThrow(() -> FamHttpException.notFound(ErrorCode.INVALID_APPLICATION_ID,
            "No CSS integration %d.".formatted(integrationId)));
    if (environments.isEmpty()) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_OPERATION,
          "Integration %d has no environments.".formatted(integrationId));
    }
    return environments;
  }

  /** A rename's new text, trimmed; a blank description is none. */
  private record RoleText(String displayName, String description) {}

  private static RoleText validateRoleText(String roleCode, CssRoleUpdateRequest request) {
    if (roleCode == null || roleCode.isBlank()
        || CssRoleNaming.MARKERS.contains(roleCode) || CssRoleNaming.isSidecarRole(roleCode)) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_OPERATION,
          "Only an application's own roles can be renamed.");
    }
    String displayName = request.roleName().trim();
    String description = request.description() == null || request.description().isBlank()
        ? null : request.description().trim();

    for (String sidecar : sidecarsFor(roleCode, displayName, description)) {
      if (sidecar.length() > CssRoleNaming.MAX_ROLE_NAME_LENGTH) {
        throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER,
            "That name or description is too long to store for %s. Shorten it and try again."
                .formatted(roleCode));
      }
    }
    return new RoleText(displayName, description);
  }

  private static List<String> sidecarsFor(String roleCode, String displayName, String description) {
    List<String> sidecars = new ArrayList<>();
    sidecars.add(CssRoleNaming.buildLabelRoleName(roleCode, displayName));
    if (description != null) {
      sidecars.add(CssRoleNaming.buildDescriptionRoleName(roleCode, description));
    }
    return sidecars;
  }

  /** What renaming a role in one environment would replace, read before anything is written. */
  private record SidecarSwap(
      String environment, String roleCode, List<String> oldSidecars, List<String> newSidecars,
      Set<String> existing, String previousName, String previousDescription) {

    boolean unchanged() {
      return new HashSet<>(oldSidecars).equals(new HashSet<>(newSidecars));
    }
  }

  /** What one applied swap created and deleted, so it can be put back. */
  private record SwapResult(List<String> created, List<String> deleted) {}

  /**
   * Read what renaming would change in one environment. Writes nothing.
   *
   * @return empty when the role does not exist in that environment
   */
  private Optional<SidecarSwap> planSidecarSwap(
      int integrationId, String environment, String roleCode, RoleText text) {

    List<CssRoleDto> roles = cssApiService.getRoles(integrationId, environment);
    if (roles.stream().noneMatch(role -> roleCode.equals(role.name()))) {
      return Optional.empty();
    }

    // Every sidecar this code has, not just the first: a hand-made duplicate, or
    // a swap that failed before this code existed, goes too.
    List<String> oldSidecars = roles.stream()
        .map(CssRoleDto::name)
        .filter(name -> CssRoleNaming.parseLabel(name)
                .or(() -> CssRoleNaming.parseDescription(name))
                .filter(label -> roleCode.equals(label.roleCode()))
                .isPresent())
        .toList();

    return Optional.of(new SidecarSwap(
        environment, roleCode, oldSidecars,
        sidecarsFor(roleCode, text.displayName(), text.description()),
        roles.stream().map(CssRoleDto::name).collect(java.util.stream.Collectors.toSet()),
        sidecarText(roles, CssRoleNaming::parseLabel).get(roleCode),
        sidecarText(roles, CssRoleNaming::parseDescription).get(roleCode)));
  }

  /**
   * Create the new sidecars, then delete the old ones.
   *
   * <p>A failure part-way is undone before returning - what was created is
   * deleted, what was deleted is created again - so the environment is left with
   * its old text, and the caller is told it did not take.
   */
  private SwapResult applySidecarSwap(int integrationId, SidecarSwap swap) {
    List<String> created = new ArrayList<>();
    List<String> deleted = new ArrayList<>();
    try {
      for (String sidecar : swap.newSidecars()) {
        if (!swap.existing().contains(sidecar)
            && cssApiService.createRole(integrationId, swap.environment(), sidecar)) {
          created.add(sidecar);
        }
      }
      for (String sidecar : swap.oldSidecars()) {
        if (!swap.newSidecars().contains(sidecar)) {
          cssApiService.deleteRole(integrationId, swap.environment(), sidecar);
          deleted.add(sidecar);
        }
      }
    } catch (RuntimeException e) {
      undoSidecarSwap(integrationId, swap.environment(), created, deleted);
      log.warn("Could not update the name of {} on integration {} ({}); the previous name "
          + "was put back: {}", swap.roleCode(), integrationId, swap.environment(),
          e.getMessage());
      throw FamHttpException.internalError(ErrorCode.UNKNOWN_STATE,
          "The role's name could not be changed in CSS, so it has been left as it was. "
              + "Try again in a moment.");
    }
    return new SwapResult(created, deleted);
  }

  private void recordRename(
      int integrationId, SidecarSwap swap, RoleText text, Requester requester) {
    log.info("Renamed {} on integration {} ({}) from \"{}\" to \"{}\".",
        swap.roleCode(), integrationId, swap.environment(), swap.previousName(),
        text.displayName());
    auditWriteService.storeRoleUpdated(requester, integrationId, swap.environment(),
        swap.roleCode(), text.displayName(), text.description(),
        swap.previousName(), swap.previousDescription());
  }

  /**
   * Put the old sidecars back after a swap that failed part-way.
   *
   * <p>Best effort, and logged loudly when it cannot be done: at that point the
   * role may show the wrong name, or none, until someone fixes it in the console.
   */
  private void undoSidecarSwap(
      int integrationId, String environment, List<String> created, List<String> deleted) {
    for (String sidecar : deleted) {
      try {
        cssApiService.createRole(integrationId, environment, sidecar);
      } catch (RuntimeException e) {
        log.error("Could not restore {} on integration {} ({}) after a failed rename: {}. "
            + "Recreate it in the CSS console.", sidecar, integrationId, environment,
            e.getMessage());
      }
    }
    rollback(integrationId, environment, created);
  }

  /** One role as the picker sees it, read back after a change. */
  private CssRoleOptionDto requireRoleOption(
      int integrationId, String environment, String roleCode) {
    return getRoles(integrationId, environment).stream()
        .filter(option -> roleCode.equals(option.name()))
        .findFirst()
        .orElseThrow(() -> FamHttpException.notFound(ErrorCode.INVALID_OPERATION,
            "No role named %s exists in this application.".formatted(roleCode)));
  }

  /**
   * Remove a role from an integration.
   *
   * <p><b>This revokes access.</b> Deleting a role in Keycloak takes it away from
   * everyone holding it; there is no separate step and no way back. The count of
   * affected people is read before anything is deleted and recorded in the audit,
   * because CSS keeps no trace of a role once it is gone.
   *
   * <p>One role on the screen is up to several in CSS, and all of them go:
   *
   * <pre>
   * FREP_EDITOR                                      the role
   * FREP_EDITOR_DISTRICT-DCC                         derived, one per scope granted
   * FREP_EDITOR_DISTRICT-DKA                         derived
   * FAM:LABEL:FREP_EDITOR:FREP Editor                sidecar, holds the description
   * </pre>
   *
   * <p><b>Scope markers are never removed.</b> {@code HAS_DISTRICT_ROLE} is shared
   * by every scoped role on the integration - {@link #createRole} creates it once
   * and reuses it - so deleting it would silently unscope the rest.
   *
   * <p>Deletion order is deliberate: the derived roles first, then the role, then
   * the sidecar. The derived roles are where a scoped role's access actually
   * lives, so if this fails partway the access is already gone rather than left
   * behind on a role the screen no longer shows.
   *
   * @return what was removed, so the screen can say so rather than guess
   */
  public CssRoleDeleteResultDto deleteRole(
      int integrationId, String environment, String roleName, Requester requester) {

    refuseSelfRoleManagement(integrationId);
    if (roleName == null || roleName.isBlank()) {
      throw FamHttpException.badRequest(
          ErrorCode.INVALID_REQUEST_PARAMETER, "A role name is required.");
    }
    if (CssRoleNaming.MARKERS.contains(roleName)) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_OPERATION,
          "%s is a scope marker shared by every scoped role in this application, "
              .formatted(roleName)
              + "not a role of its own. Removing it would unscope the others.");
    }
    if (CssRoleNaming.isSidecarRole(roleName)) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_OPERATION,
          "That is a name or description held on a sidecar role, not a role. It is "
              + "removed with the role it describes.");
    }

    List<CssRoleDto> roles = cssApiService.getRoles(integrationId, environment);

    if (roles.stream().noneMatch(role -> roleName.equals(role.name()))) {
      throw FamHttpException.notFound(ErrorCode.INVALID_OPERATION,
          "No role named %s exists in this application.".formatted(roleName));
    }

    // Derived roles carry the scope in their name; the base role is what the
    // screen shows. Anything whose base name is this role belongs to it.
    List<String> derived = roles.stream()
        .map(CssRoleDto::name)
        .filter(name -> !name.equals(roleName))
        .filter(name -> {
          CssRoleNaming.ScopedRoleName parsed = CssRoleNaming.parse(name);
          return parsed.isScoped() && roleName.equals(parsed.baseRoleName());
        })
        .toList();

    String displayName = sidecarText(roles, CssRoleNaming::parseLabel).get(roleName);

    // Both kinds: a role's name and its description are separate sidecars, and
    // leaving either behind would have it describe a role that no longer exists.
    List<String> sidecars = roles.stream()
        .map(CssRoleDto::name)
        .filter(name -> CssRoleNaming.parseLabel(name)
            .or(() -> CssRoleNaming.parseDescription(name))
            .map(label -> roleName.equals(label.roleCode()))
            .orElse(false))
        .toList();

    // Before deleting: afterwards the assignments are gone and uncountable.
    List<String> accessBearing = new ArrayList<>(derived);
    accessBearing.add(roleName);
    int membersAffected = countMembers(integrationId, environment, accessBearing);

    // Delegations naming this role, on FAM's own integration. Withdrawn FIRST,
    // for the same reason derived roles go before the base role: they carry
    // authority, and a delegation outliving its role is not inert. A grant
    // creates a role it cannot find, so a delegated administrator holding an
    // orphaned delegation could grant the deleted role and bring it back.
    List<String> delegations = delegationsNaming(integrationId, environment, roleName);
    List<String> removedDelegations = new ArrayList<>();

    for (String delegation : delegations) {
      try {
        cssApiService.deleteRole(ownIntegrationId(), ownEnvironment(), delegation);
        removedDelegations.add(delegation);
      } catch (RuntimeException e) {
        log.error("Could not withdraw delegation {} while removing role {}: {}",
            delegation, roleName, e.getMessage());
        throw FamHttpException.internalError(ErrorCode.UNKNOWN_STATE,
            "Withdrew %s, then failed on %s. The role itself was not removed."
                .formatted(
                    removedDelegations.isEmpty() ? "nothing" : String.join(", ", removedDelegations),
                    delegation));
      }
    }

    List<String> removed = new ArrayList<>();
    List<String> ordered = new ArrayList<>(derived);
    ordered.add(roleName);
    ordered.addAll(sidecars);

    for (String name : ordered) {
      try {
        cssApiService.deleteRole(integrationId, environment, name);
        removed.add(name);
      } catch (RuntimeException e) {
        // Not rolled back, because a deletion cannot be undone - the roles
        // already removed are gone. Reporting what did go is the most useful
        // thing left to do.
        log.error("Removing role {} on integration {} ({}) failed after removing {}: {}",
            name, integrationId, environment, removed, e.getMessage());
        // UNKNOWN_STATE rather than a plain upstream error: the accurate thing to
        // report is that the application is now half-deleted, not that one call
        // failed.
        throw FamHttpException.internalError(ErrorCode.UNKNOWN_STATE,
            "Removed %s, then failed on %s. The rest may need removing by hand in the "
                .formatted(removed.isEmpty() ? "nothing" : String.join(", ", removed), name)
                + "CSS console.");
      }
    }

    log.info("Removed CSS role {} on integration {} ({}): {} role(s), {} delegation(s), "
        + "{} member(s) affected.",
        roleName, integrationId, environment, removed.size(), removedDelegations.size(),
        membersAffected);

    auditWriteService.storeRoleDeleted(
        requester, integrationId, environment, roleName, displayName, removed, membersAffected);

    return new CssRoleDeleteResultDto(
        roleName, removed, removedDelegations, membersAffected);
  }

  /**
   * Appoint somebody as a delegated administrator for one role.
   *
   * <p>Port of legacy's {@code create_access_control_privilege_many}. Appointing
   * <em>is</em> granting a role - the delegation role
   * {@code DELEGATED_ADMIN_<id>_<ENV>__<ROLE>} on FAM's own integration - so this
   * follows the grant path's shape: create the role if it does not exist yet,
   * then assign it.
   *
   * <p><b>One delegation per scope value.</b> Appointing somebody for three
   * districts creates three delegation roles, because a grant assigns per-scope
   * roles and a delegation must name exactly what it authorises. Delegating the
   * bare base role of a scoped role would authorise nothing.
   *
   * <p>The appointment itself is audited against the application being
   * administered rather than FAM's own integration: the change is "who may grant
   * FREP's Submitter role", and looking for it under FAM would be surprising.
   */
  public List<CssUserRoleAssignmentResult> appointDelegatedAdmin(
      int integrationId, String environment, CssDelegatedAdminRequest request,
      Requester requester) {

    authorizationService.requireDelegatedAdminManagement(requester, integrationId, environment);

    // Legacy's enforce_self_grant_guard. Without it an application administrator
    // could delegate themselves roles, which is pointless at best and, once the
    // tiers diverge further, a way to keep authority after losing the higher one.
    authorizationService.forbidSelfGrant(requester, request.userGuid(), environment);

    // A Business BCeID administrator may only appoint within their own
    // organisation, the same rule the grant path applies.
    targetOrganizationGuard.requireSameOrganization(
        requester, apiInstanceEnvResolver.resolveDirectory(environment),
        request.userType(), request.userGuid());

    Integer ownIntegrationId = ownIntegrationId();
    String ownEnvironment = ownEnvironment();
    String username = cssUsername(request.userGuid(), request.userType());

    List<String> delegations = delegationRoleNames(integrationId, environment, request);

    Set<String> existing = new HashSet<>();
    cssApiService.getRoles(ownIntegrationId, ownEnvironment)
        .forEach(role -> existing.add(role.name()));

    List<CssUserRoleAssignmentResult> results = new ArrayList<>();
    List<String> assignable = new ArrayList<>();

    for (String delegation : delegations) {
      try {
        boolean created = false;
        if (!existing.contains(delegation)) {
          cssApiService.createRole(ownIntegrationId, ownEnvironment, delegation);
          created = true;
        }
        assignable.add(delegation);
        results.add(new CssUserRoleAssignmentResult(
            delegation, created, false, null, EmailSendingStatus.NOT_REQUIRED));
      } catch (RuntimeException e) {
        log.warn("Could not create delegation role {}: {}", delegation, e.getMessage());
        results.add(CssUserRoleAssignmentResult.failed(delegation, e.getMessage()));
      }
    }

    if (assignable.isEmpty()) {
      return results;
    }

    try {
      cssApiService.assignUserRoles(ownIntegrationId, ownEnvironment, username, assignable);
      results.replaceAll(result -> assignable.contains(result.roleName())
          ? new CssUserRoleAssignmentResult(result.roleName(), result.roleCreated(), true, null,
              EmailSendingStatus.NOT_REQUIRED)
          : result);
    } catch (RuntimeException e) {
      log.error("Could not appoint {} as a delegated administrator: {}",
          username, e.getMessage());
      results.replaceAll(result -> assignable.contains(result.roleName())
          ? CssUserRoleAssignmentResult.failed(result.roleName(), e.getMessage())
          : result);
      return results;
    }

    log.info("Appointed {} as delegated administrator of {} on integration {} ({}).",
        username, delegations, integrationId, environment);

    /*
      Welcome them, with the delegated administrator's guide attached - legacy
      sent this from the same place. One email per request, which is one per
      role: the screen appoints role by role, and each message says what that
      role is and what it is limited to.
    */
    EmailSendingStatus emailStatus = adminAppointedEmailService.notifyDelegatedAdmin(
        request.targetUserEmail(),
        applicationLabel(integrationId, environment),
        roleDisplayName(integrationId, environment, request.roleName()),
        request.scopes().stream().flatMap(scope -> scope.values().stream()).toList());
    results.replaceAll(result -> result.assigned() ? result.withEmailStatus(emailStatus) : result);

    auditWriteService.storeCssGranted(
        requester, request.userGuid(), request.userType(),
        integrationId, environment, request.roleName(), results);

    return results;
  }

  /**
   * Appoint somebody as an application administrator.
   *
   * <p>Simpler than a delegation, and deliberately so: an application
   * administrator is authorised over the <em>application</em>, so there is no
   * role to name and no scope to choose. One role,
   * {@code APP_ADMIN_<id>_<ENV>}, on FAM's own integration.
   *
   * <p>FAM administrators only - see
   * {@link ca.bc.gov.nrs.fam.security.AuthorizationService#requireApplicationAdminManagement}.
   * An application administrator used to be able to appoint a peer, which let a
   * tier grow itself without anyone above it being asked.
   */
  public CssUserRoleAssignmentResult appointApplicationAdmin(
      int integrationId, String environment, CssAdministratorAppointRequest request,
      Requester requester) {

    authorizationService.requireApplicationAdminManagement(requester);
    requireIdirAdministrator(request.userType(), "an application administrator");
    authorizationService.forbidSelfGrant(requester, request.userGuid(), environment);
    targetOrganizationGuard.requireSameOrganization(
        requester, apiInstanceEnvResolver.resolveDirectory(environment),
        request.userType(), request.userGuid());

    Integer ownIntegrationId = ownIntegrationId();
    String ownEnvironment = ownEnvironment();
    String username = cssUsername(request.userGuid(), request.userType());
    String roleName = FamAdminRole.appAdmin(integrationId, environment);

    boolean created = false;
    try {
      boolean exists = cssApiService.getRoles(ownIntegrationId, ownEnvironment).stream()
          .anyMatch(role -> roleName.equals(role.name()));
      if (!exists) {
        cssApiService.createRole(ownIntegrationId, ownEnvironment, roleName);
        created = true;
      }
      cssApiService.assignUserRoles(
          ownIntegrationId, ownEnvironment, username, List.of(roleName));
    } catch (RuntimeException e) {
      log.error("Could not appoint {} as an application administrator: {}",
          username, e.getMessage());
      return CssUserRoleAssignmentResult.failed(roleName, e.getMessage());
    }

    log.info("Appointed {} as application administrator of integration {} ({}).",
        username, integrationId, environment);

    // Welcome them, with the application administrator's guide attached.
    EmailSendingStatus emailStatus = adminAppointedEmailService.notifyApplicationAdmin(
        request.targetUserEmail(), applicationLabel(integrationId, environment));

    CssUserRoleAssignmentResult result = new CssUserRoleAssignmentResult(
        roleName, created, true, null, emailStatus);

    auditWriteService.storeCssGranted(
        requester, request.userGuid(), request.userType(),
        integrationId, environment, roleName, List.of(result));

    return result;
  }

  /**
   * Remove somebody's application administrator role.
   *
   * <p>FAM administrators only, as appointing one is: otherwise two application
   * administrators could remove each other.
   */
  public void removeApplicationAdmin(
      int integrationId, String environment, CssAdministratorAppointRequest request,
      Requester requester) {

    authorizationService.requireApplicationAdminManagement(requester);
    // Removing yourself is refused for the same reason appointing yourself is:
    // an administrator who can drop their own tier mid-session leaves the screen
    // in a state that disagrees with their token until they sign in again.
    authorizationService.forbidSelfGrant(requester, request.userGuid(), environment);

    String roleName = FamAdminRole.appAdmin(integrationId, environment);
    cssApiService.removeUserRole(ownIntegrationId(), ownEnvironment(),
        cssUsername(request.userGuid(), request.userType()), roleName);

    log.info("Removed application administration of integration {} ({}) from {}.",
        integrationId, environment, request.userGuid());

    auditWriteService.storeCssRevoked(
        requester, request.userGuid(), request.userType(),
        integrationId, environment, roleName, List.of(roleName));
  }

  /**
   * These two tiers are held by IDIR users only.
   *
   * <p>An application administrator grants every role the application defines and
   * appoints delegated administrators; a DevOps administrator decides what those
   * roles are. Both are authority over the application itself rather than over
   * work done in it, and that belongs to staff.
   *
   * <p>A delegated administrator is deliberately not restricted: delegating the
   * right to grant one role to somebody's own organisation is the case that tier
   * exists for, and a Business BCeID administrator is already penned in by
   * {@code TargetOrganizationGuard}.
   *
   * <p>Refused as a bad request rather than as a forbidden one: nothing is wrong
   * with the caller, and the answer would be the same whoever asked.
   */
  private static void requireIdirAdministrator(
      ca.bc.gov.nrs.fam.constants.UserType userType, String tier) {

    if (userType != ca.bc.gov.nrs.fam.constants.UserType.IDIR) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER,
          "Only an IDIR user can be %s. Business BCeID users may be delegated "
              .formatted(tier)
              + "administrators instead, which lets them grant particular roles.");
    }
  }

  /**
   * Appoint somebody a DevOps administrator of one application.
   *
   * <p>Assigns {@code DEVOPS_ADMIN_<id>_<ENV>} on FAM's own integration, the same
   * shape as an application administrator - the application has to be named
   * inside the role because the role lives on FAM's integration, not the
   * application's.
   *
   * <p><b>FAM administrators only</b>, unlike appointing an application
   * administrator, which a peer may do. Defining an application's roles is not
   * authority an application administrator holds, so they cannot hand it out
   * either; letting them would be a way to acquire it by proxy.
   */
  public CssUserRoleAssignmentResult appointDevopsAdmin(
      int integrationId, String environment, CssAdministratorAppointRequest request,
      Requester requester) {

    authorizationService.requireDevopsAdminManagement(requester);
    requireIdirAdministrator(request.userType(), "a DevOps administrator");
    authorizationService.forbidSelfGrant(requester, request.userGuid(), environment);
    targetOrganizationGuard.requireSameOrganization(
        requester, apiInstanceEnvResolver.resolveDirectory(environment),
        request.userType(), request.userGuid());

    Integer ownIntegrationId = ownIntegrationId();
    String ownEnvironment = ownEnvironment();
    String username = cssUsername(request.userGuid(), request.userType());
    String roleName = FamAdminRole.devopsAdmin(integrationId, environment);

    boolean created = false;
    try {
      boolean exists = cssApiService.getRoles(ownIntegrationId, ownEnvironment).stream()
          .anyMatch(role -> roleName.equals(role.name()));
      if (!exists) {
        cssApiService.createRole(ownIntegrationId, ownEnvironment, roleName);
        created = true;
      }
      cssApiService.assignUserRoles(
          ownIntegrationId, ownEnvironment, username, List.of(roleName));
    } catch (RuntimeException e) {
      log.error("Could not appoint {} as a DevOps administrator: {}", username, e.getMessage());
      return CssUserRoleAssignmentResult.failed(roleName, e.getMessage());
    }

    log.info("Appointed {} as DevOps administrator of integration {} ({}).",
        username, integrationId, environment);

    CssUserRoleAssignmentResult result = new CssUserRoleAssignmentResult(
        roleName, created, true, null, EmailSendingStatus.NOT_REQUIRED);

    auditWriteService.storeCssGranted(
        requester, request.userGuid(), request.userType(),
        integrationId, environment, roleName, List.of(result));

    return result;
  }

  /** Remove somebody's DevOps administrator role. */
  public void removeDevopsAdmin(
      int integrationId, String environment, CssAdministratorAppointRequest request,
      Requester requester) {

    authorizationService.requireDevopsAdminManagement(requester);
    // Removing yourself is refused for the same reason appointing yourself is:
    // dropping your own tier mid-session leaves the screen disagreeing with the
    // token until the next sign-in.
    authorizationService.forbidSelfGrant(requester, request.userGuid(), environment);

    String roleName = FamAdminRole.devopsAdmin(integrationId, environment);
    cssApiService.removeUserRole(ownIntegrationId(), ownEnvironment(),
        cssUsername(request.userGuid(), request.userType()), roleName);

    log.info("Removed DevOps administration of integration {} ({}) from {}.",
        integrationId, environment, request.userGuid());

    auditWriteService.storeCssRevoked(
        requester, request.userGuid(), request.userType(),
        integrationId, environment, roleName, List.of(roleName));
  }

  /**
   * Withdraw one delegation.
   *
   * <p>Removes the assignment, not the delegation role itself - the role stays
   * defined and may be held by others, exactly as revoking an application role
   * leaves that role in place.
   */
  public void removeDelegatedAdmin(
      int integrationId, String environment, CssDelegatedAdminRequest request,
      Requester requester) {

    authorizationService.requireDelegatedAdminManagement(requester, integrationId, environment);
    authorizationService.forbidSelfGrant(requester, request.userGuid(), environment);
    targetOrganizationGuard.requireSameOrganization(
        requester, apiInstanceEnvResolver.resolveDirectory(environment),
        request.userType(), request.userGuid());

    String username = cssUsername(request.userGuid(), request.userType());
    List<String> delegations = delegationRoleNames(integrationId, environment, request);

    for (String delegation : delegations) {
      cssApiService.removeUserRole(
          ownIntegrationId(), ownEnvironment(), username, delegation);
    }

    log.info("Removed delegated administration of {} from {} on integration {} ({}).",
        delegations, username, integrationId, environment);

    auditWriteService.storeCssRevoked(
        requester, request.userGuid(), request.userType(),
        integrationId, environment, request.roleName(), delegations);
  }

  /** The delegation roles a request describes, one per scope value. */
  private static List<String> delegationRoleNames(
      int integrationId, String environment, CssDelegatedAdminRequest request) {

    // Mirrors the grant path exactly: a delegation must name the role a grant
    // will actually assign, or it authorises nothing.
    return scopedRoleNames(request.roleName(), request.scopes()).stream()
        .map(roleName -> FamAdminRole.delegation(integrationId, environment, roleName))
        .toList();
  }


  /**
   * Every concrete scope combination a request names, as role-name suffixes.
   *
   * <p>A role scoped by district <em>and</em> forest client is granted against a
   * <em>pair</em>, so three districts and two clients authorise six pairs. The
   * cross-product is the honest reading of a compound scope: being a submitter
   * for DCC and for client 00001012 is not the same as being one for either.
   *
   * <p>It also multiplies fast, and each combination is a CSS role to create and
   * assign. {@link #MAX_SCOPE_COMBINATIONS} refuses a request that would run
   * away rather than spending minutes on API calls somebody did not intend.
   */
  private static List<List<CssRoleNaming.Scope>> scopeCombinations(
      List<CssScopeSelection> scopes) {

    List<CssScopeSelection> present = scopes.stream()
        .filter(scope -> !scope.values().isEmpty())
        .toList();

    // Values with no type would fall through to the base role - a grant that
    // looks scoped and is not. The old shape guarded this with a scope_type
    // check; the guard has to survive the shape change.
    boolean untyped = present.stream()
        .anyMatch(scope -> scope.type() == null || scope.type().isBlank());
    if (untyped) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER,
          "Each scope must name its type, e.g. DISTRICT, alongside its values.");
    }
    if (present.isEmpty()) {
      return List.of();
    }

    long total = 1;
    for (CssScopeSelection scope : present) {
      // Distinct first: a repeated value would inflate the count and then name
      // the same role twice.
      total *= new LinkedHashSet<>(scope.values()).size();
    }
    if (total > MAX_SCOPE_COMBINATIONS) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER,
          ("This would create %d scoped roles, more than the %d allowed in one request. "
              + "A role scoped by more than one thing is granted for every combination, "
              + "so the values multiply. Grant it in smaller batches.")
              .formatted(total, MAX_SCOPE_COMBINATIONS));
    }

    List<List<CssRoleNaming.Scope>> combinations = new ArrayList<>();
    combinations.add(List.of());
    for (CssScopeSelection scope : present) {
      List<List<CssRoleNaming.Scope>> next = new ArrayList<>();
      for (List<CssRoleNaming.Scope> so_far : combinations) {
        for (String value : new LinkedHashSet<>(scope.values())) {
          List<CssRoleNaming.Scope> extended = new ArrayList<>(so_far);
          extended.add(new CssRoleNaming.Scope(scope.type(), value));
          next.add(List.copyOf(extended));
        }
      }
      combinations = next;
    }
    return List.copyOf(combinations);
  }

  /** Concrete role names for a request, one per scope combination. */
  private static List<String> scopedRoleNames(String roleName, List<CssScopeSelection> scopes) {
    List<List<CssRoleNaming.Scope>> combinations = scopeCombinations(scopes);
    if (combinations.isEmpty()) {
      return List.of(roleName);
    }
    // Distinct, because two identical combinations would name the same role
    // twice and report it twice.
    return List.copyOf(new LinkedHashSet<>(combinations.stream()
        .map(combination -> CssRoleNaming.buildScopedRoleName(roleName, combination))
        .toList()));
  }

  /** FAM's own integration, where every administrative role lives. */
  /**
   * FAM's own integration id, or null when it has not been configured.
   *
   * <p>Unlike {@link #ownIntegrationId()} this does not throw. Reading the
   * application picker must not fail because the id is missing - the picker is
   * how somebody would reach the screen that tells them so.
   */
  private Integer configuredOwnIntegrationId() {
    return famProperties.integration() == null
        || famProperties.integration().css() == null
        ? null
        : famProperties.integration().css().ownIntegrationId();
  }

  /**
   * Whether a role on FAM's own integration is really about another application.
   *
   * <p>FAM's integration carries two unlike things. {@code FAM_ADMIN} is access
   * to FAM - a person holding it is a FAM user, and belongs on FAM's user list.
   * {@code APP_ADMIN_22264_DEV} and {@code DELEGATED_ADMIN_22264_DEV__ROLE} are
   * not: they record who administers FREP, and they live here only because a
   * token carries just the roles of the client it was issued to, so an
   * administrator's role has to sit on FAM's integration to reach FAM at all.
   *
   * <p>Listing their holders as FAM users put every application administrator
   * and every delegated administrator in the province on FAM's Users tab. They
   * already have their own tabs, per application, which is where the question
   * "who administers FREP" is actually asked.
   *
   * <p>Keyed on the tier, not on {@link FamAdminRole#targetOf}. That parses the
   * integration id out of the suffix and answers empty when it cannot - so an
   * {@code APP_ADMIN_} role somebody typed by hand in the CSS console would fail
   * to parse and be kept, which is the one case this most needs to catch. The
   * tier is decided by the prefix alone and has no such gap.
   *
   * <p>Anything that is not an administrative role at all is kept, so
   * {@code FAM_ADMIN} stays and so would a role FAM defines for itself later.
   */
  private static boolean administersAnotherApplication(String roleName) {
    return FamAdminRole.tierOf(roleName)
        .filter(tier -> tier != AdminRoleAuthGroup.FAM_ADMIN)
        .isPresent();
  }

  /** Null-safe on both sides: an unconfigured id matches no integration. */
  private static boolean isOwnIntegration(Integer integrationId, Integer ownIntegrationId) {
    return integrationId != null && integrationId.equals(ownIntegrationId);
  }

  private Integer ownIntegrationId() {
    Integer ownIntegrationId = famProperties.integration() == null
        || famProperties.integration().css() == null
        ? null
        : famProperties.integration().css().ownIntegrationId();

    if (ownIntegrationId == null) {
      throw FamHttpException.internalError(ErrorCode.UNKNOWN_STATE,
          "FAM's own CSS integration id is not configured, so delegated "
              + "administrators cannot be managed. Set CSS_OWN_INTEGRATION_ID.");
    }
    return ownIntegrationId;
  }

  /**
   * The environment of FAM's own integration that administrative roles live in:
   * the one this deployment signs people in through.
   *
   * <p><b>Not the environment of the application being administered.</b> The
   * application's environment is already inside the role name -
   * {@code APP_ADMIN_22264_TEST} - and a token only carries the roles of the
   * client it was issued to, which for FAM PROD is FAM's {@code prod} client. A
   * role for a TEST application written to FAM's {@code test} client reported
   * success and never reached the token of anyone signing in to FAM PROD, so
   * only the PROD appointments made there ever took effect.
   *
   * @throws FamHttpException when the deployment environment is not one CSS has -
   *     guessing would put the appointment on a client nobody signs in through
   */
  private String ownEnvironment() {
    String environment = famProperties.deploymentEnvironment() == null
        ? "" : famProperties.deploymentEnvironment().trim().toLowerCase(Locale.ROOT);

    if (!List.of("dev", "test", "prod").contains(environment)) {
      throw FamHttpException.internalError(ErrorCode.UNKNOWN_STATE,
          "FAM's deployment environment '%s' is not dev, test or prod, so administrators "
              .formatted(famProperties.deploymentEnvironment())
              + "cannot be managed. Set FAM_DEPLOYMENT_ENVIRONMENT.");
    }
    return environment;
  }

  private String cssUsername(String userGuid, ca.bc.gov.nrs.fam.constants.UserType userType) {
    try {
      FamProperties.Integration.Css css = famProperties.integration().css();
      return CssRoleNaming.buildUsername(userGuid, userType,
          css.idpAliases().idir(), css.idpAliases().bceidBusiness());
    } catch (IllegalArgumentException e) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER, e.getMessage());
    }
  }

  /**
   * The concrete role names one person already holds in one application.
   *
   * <p>The names, not the base roles: a scoped grant is its own role in CSS, so
   * {@code CHR_FREP_EDITOR_DISTRICT-DCC} is what tells you whether this exact
   * grant has already been made rather than merely a similar one.
   *
   * <p>Best effort. CSS being unreachable answers "holds nothing", which lets
   * the caller carry on and at worst re-grant something harmlessly - the
   * assignment itself is idempotent. Failing here would turn an outage into a
   * refused grant, which is the worse trade.
   */
  public Set<String> rolesHeldBy(
      int integrationId, String environment,
      String userGuid, ca.bc.gov.nrs.fam.constants.UserType userType) {

    try {
      return cssApiService
          .getUserRoles(integrationId, environment, cssUsername(userGuid, userType))
          .stream()
          .map(CssRoleDto::name)
          .collect(java.util.stream.Collectors.toSet());
    } catch (RuntimeException e) {
      log.warn("Could not read what {} already holds on integration {} ({}): {}",
          userGuid, integrationId, environment, e.getMessage());
      return Set.of();
    }
  }

  /**
   * The people administering one application, at one tier.
   *
   * <p>Backs the Delegated admins and Application admins tabs.
   *
   * <p><b>Read from FAM's own integration, not the application's.</b> An
   * administrator holds {@code APP_ADMIN_<id>_<ENV>} or
   * {@code DELEGATED_ADMIN_<id>_<ENV>} on FAM's integration - the application is
   * named inside the role rather than implied by where the role lives, because a
   * token only ever carries roles of the client it was issued to. This is why
   * administrators never appear in the application's own user list, and why these
   * tabs are a second read rather than a filter over the first.
   *
   * <p><b>Two environments, used for different things.</b> The application's
   * names the role - {@code APP_ADMIN_<id>_TEST} - while FAM's own deployment
   * environment decides which of FAM's clients it is read from, because that is
   * the client whose tokens it has to reach. See {@link #ownEnvironment()}. This
   * read has to agree with the appointment paths exactly: a write and a read that
   * disagree about the environment is an appointment that lands where the table
   * does not look, reporting success and showing nothing.
   *
   * @throws FamHttpException when FAM's own integration id is not configured -
   *     without it there is nowhere to look, and guessing would list the wrong
   *     application's administrators
   */
  public List<CssAdministratorRowDto> getAdministrators(
      int integrationId, String environment, AdminRoleAuthGroup tier) {

    Integer ownIntegrationId = famProperties.integration() == null
        || famProperties.integration().css() == null
        ? null
        : famProperties.integration().css().ownIntegrationId();

    if (ownIntegrationId == null) {
      throw FamHttpException.internalError(ErrorCode.UNKNOWN_STATE,
          "FAM's own CSS integration id is not configured, so its administrators "
              + "cannot be read. Set CSS_OWN_INTEGRATION_ID.");
    }

    /*
        Everything below is a read of CSS or the forest client API, and most of
        it is independent. It used to run strictly in turn - the labels, then the
        organisation names, then one membership read per delegation role - so a
        delegated-admin tab cost one CSS round trip per delegation, end to end,
        and was far slower than the users tab beside it. The labels are now read
        while the roster is, and the membership reads go out a few at a time the
        same way the users tab's do.
    */
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      return readAdministrators(executor, ownIntegrationId, integrationId, environment, tier);
    }
  }

  private List<CssAdministratorRowDto> readAdministrators(
      ExecutorService executor, int ownIntegrationId,
      int integrationId, String environment, AdminRoleAuthGroup tier) {

    // What each delegated role is called, as opposed to what it is coded.
    //
    // Read from the APPLICATION's integration, not FAM's own: the delegation
    // roles live on FAM's, but the label is held in a sidecar beside the role
    // it names, which is the application's. Fetched once, and only for the tier
    // that has a role to name - an application administrator is delegated none.
    // Started first: it needs nothing else here, and it is a whole role list.
    Future<Map<String, String>> displayNamesRead = executor.submit(() ->
        tier == AdminRoleAuthGroup.DELEGATED_ADMIN
            ? sidecarText(cssApiService.getRoles(integrationId, environment),
                CssRoleNaming::parseLabel)
            : Map.<String, String>of());

    // The two tiers are shaped differently. An application administrator holds
    // one role; a delegated administrator holds one role PER DELEGATION, so the
    // roster is the union of everyone holding any delegation for this
    // application - and each row names the role that person was delegated.
    List<String> roleNames = switch (tier) {
      case APP_ADMIN -> List.of(FamAdminRole.appAdmin(integrationId, environment));
      // One role, like an application administrator - a DevOps administrator is
      // delegated nothing; they manage every role this application defines.
      case DEVOPS_ADMIN -> List.of(FamAdminRole.devopsAdmin(integrationId, environment));
      case DELEGATED_ADMIN -> delegationRolesOn(ownIntegrationId, integrationId, environment);
      case FAM_ADMIN -> throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER,
          "FAM administrators are not specific to an application.");
    };

    // Absent for an application administrator, who is not delegated any single
    // role - they administer everything the application defines. Split once per
    // role rather than per holder: it depends only on the role.
    Map<String, CssRoleNaming.ScopedRoleName> delegations = new LinkedHashMap<>();
    for (String roleName : roleNames) {
      FamAdminRole.delegatedRoleOf(roleName)
          .map(CssRoleNaming::parse)
          .ifPresent(parsed -> delegations.put(roleName, parsed));
    }

    // Every organisation the roster names, in one lookup for the whole tab -
    // alongside the membership reads rather than before them. Best effort
    // already, so it cannot fail the listing.
    Future<Map<String, String>> clientNamesRead = executor.submit(() ->
        resolveClientNames(delegations.values(), environment));

    String ownEnvironment = ownEnvironment();
    Map<String, List<CssApiService.CssUserDto>> holders = readConcurrently(
        roleNames, roleName -> holdersOf(ownIntegrationId, ownEnvironment, roleName));

    Map<String, String> displayNames = await(displayNamesRead);
    Map<String, String> clientNames = await(clientNamesRead);

    List<CssAdministratorRowDto> rows = new ArrayList<>();
    for (String roleName : roleNames) {
      CssRoleNaming.ScopedRoleName delegation = delegations.get(roleName);

      for (CssApiService.CssUserDto user : holders.getOrDefault(roleName, List.of())) {

        rows.add(new CssAdministratorRowDto(
            user.displayUsername(),
            CssRoleNaming.guidFromUsername(user.username()).orElse(null),
            CssRoleNaming.domainFromUsername(user.username()).orElse(null),
            user.firstName(),
            user.lastName(),
            user.email(),
            tier,
            roleName,
            delegation == null ? null : delegation.baseRoleName(),
            delegation == null ? null : displayNames.get(delegation.baseRoleName()),
            delegation == null ? List.of() : scopesOf(delegation, clientNames)));
      }
    }

    log.debug("Returning {} {} row(s) for integration {} ({}).",
        rows.size(), tier, integrationId, environment);
    return rows;
  }

  /**
   * Every delegation role defined for one application.
   *
   * <p>Read from FAM's own integration and filtered by prefix, because a
   * delegation names the application inside the role. A plain
   * {@code DELEGATED_ADMIN_<id>_<ENV>} marker is included too, so anybody
   * appointed before delegations existed still appears.
   */
  private List<String> delegationRolesOn(
      int ownIntegrationId, int integrationId, String environment) {

    String tierRole = FamAdminRole.delegatedAdmin(integrationId, environment);

    return cssApiService.getRoles(ownIntegrationId, ownEnvironment()).stream()
        .map(CssRoleDto::name)
        .filter(name -> name.equalsIgnoreCase(tierRole)
            || name.toUpperCase(java.util.Locale.ROOT)
                .startsWith(tierRole.toUpperCase(java.util.Locale.ROOT) + "__"))
        .toList();
  }

  /**
   * Who holds one administrative role, treating "no such role" as nobody.
   *
   * <p>An administrative role only exists once somebody has been appointed, so
   * CSS answering 404 means an empty roster rather than a failure. Any other
   * status is a real problem and is rethrown.
   */
  private List<CssApiService.CssUserDto> holdersOf(
      int ownIntegrationId, String environment, String roleName) {

    try {
      return cssApiService.getUsersWithRole(ownIntegrationId, environment, roleName);
    } catch (UpstreamException e) {
      if (e.getStatus() != HttpStatus.NOT_FOUND) {
        throw e;
      }
      log.debug("No {} role on FAM's integration yet; reporting nobody.", roleName);
      return List.of();
    }
  }

  /**
   * How many people hold each role, the roles derived from it included.
   *
   * <p>One upstream request per role, which is why this is its own endpoint
   * rather than part of {@link #getRoles}: the role picker on the grant screen
   * needs roles, not counts, and should not pay for them.
   */
  public List<CssRoleMemberCountDto> getRoleMemberCounts(int integrationId, String environment) {
    List<CssRoleDto> roles = cssApiService.getRoles(integrationId, environment);

    if (roles.size() > FAN_OUT_WARN_THRESHOLD) {
      log.warn("Counting members for integration {} ({}) needs {} requests, one per role.",
          integrationId, environment, roles.size());
    }

    // Distinct users per base role. A sidecar is granted to nobody, and a marker
    // is a composite child rather than something held, so neither is queried.
    Map<String, Set<String>> byBaseRole = new HashMap<>();
    for (CssRoleDto role : roles) {
      if (CssRoleNaming.isSidecarRole(role.name())
          || CssRoleNaming.MARKERS.contains(role.name())) {
        continue;
      }
      String baseRole = CssRoleNaming.parse(role.name()).baseRoleName();
      Set<String> members = byBaseRole.computeIfAbsent(baseRole, key -> new HashSet<>());
      for (CssApiService.CssUserDto user
          : cssApiService.getUsersWithRole(integrationId, environment, role.name())) {
        members.add(user.username());
      }
    }

    return byBaseRole.entrySet().stream()
        .map(entry -> new CssRoleMemberCountDto(entry.getKey(), entry.getValue().size()))
        .toList();
  }

  /**
   * Delegations that name a role, including its per-scope ones.
   *
   * <p>Matched by parsing rather than by prefix: {@code FREP_EDITOR} must not
   * carry off {@code FREP_EDITOR_EXTRA}'s delegations, exactly as it does not
   * carry off its derived roles.
   *
   * <p>Returns nothing when FAM's own integration id is unset - there is nowhere
   * to look, and the deletion of the application's role should not be blocked by
   * a configuration fault. The startup warning already covers that case.
   */
  private List<String> delegationsNaming(
      int integrationId, String environment, String roleName) {

    Integer ownIntegrationId = famProperties.integration() == null
        || famProperties.integration().css() == null
        ? null
        : famProperties.integration().css().ownIntegrationId();

    if (ownIntegrationId == null) {
      log.warn("Cannot withdraw delegations for {}: FAM's own integration id is not set. "
          + "Any delegation naming it is now orphaned.", roleName);
      return List.of();
    }

    return cssApiService.getRoles(ownIntegrationId, ownEnvironment()).stream()
        .map(CssRoleDto::name)
        .filter(name -> FamAdminRole.delegatedRoleOf(name)
            .map(delegated -> roleName.equals(delegated)
                || roleName.equals(CssRoleNaming.parse(delegated).baseRoleName()))
            .orElse(false))
        // Only this application's: another application may define a role of the
        // same name, and its delegations are not ours to withdraw.
        .filter(name -> name.toUpperCase(java.util.Locale.ROOT).startsWith(
            FamAdminRole.delegatedAdmin(integrationId, environment)
                .toUpperCase(java.util.Locale.ROOT) + "__"))
        .toList();
  }

  /**
   * Distinct people holding any of these roles.
   *
   * <p>By username rather than by row: someone granted two districts holds two
   * roles but is one person losing access.
   */
  private int countMembers(int integrationId, String environment, List<String> roleNames) {
    Set<String> members = new HashSet<>();
    for (String roleName : roleNames) {
      for (CssApiService.CssUserDto user
          : cssApiService.getUsersWithRole(integrationId, environment, roleName)) {
        members.add(user.username());
      }
    }
    return members.size();
  }

  /**
   * Undo what a failed creation had managed to create.
   *
   * <p>Best effort by necessity: it runs because something already went wrong
   * upstream, so it cannot assume the next call will work either. A failure to
   * clean up is logged rather than thrown, so the caller still sees the error that
   * actually caused this.
   */
  private void rollback(int integrationId, String environment, List<String> roleNames) {
    for (String roleName : roleNames) {
      try {
        cssApiService.deleteRole(integrationId, environment, roleName);
      } catch (RuntimeException e) {
        log.warn("Could not remove {} after a failed role creation on integration {} ({}): {}. "
            + "It may need removing by hand in the CSS console.",
            roleName, integrationId, environment, e.getMessage());
      }
    }
  }

  /**
   * Grant a role to a user, creating a scope-specific role on demand.
   *
   * <p>Unscoped, the role is assigned as-is. Scoped, one role per scope value is
   * created if absent and those are assigned instead of the base role - the scope
   * has to live in the role name because CSS roles carry no attributes and the
   * name is what reaches the token.
   *
   * <p><b>The generated role is a plain leaf.</b> It is not composed of the base
   * role, so a token carries {@code CHR_FREP_EDITOR_DISTRICT-DCC} but not
   * {@code CHR_FREP_EDITOR}. Anything authorising on the base name has to match
   * on the prefix instead.
   *
   * <p>Roles are created but never removed, so revoking a user leaves the role
   * behind.
   *
   * <p><b>The user is created in Keycloak if they are not there yet</b>, which is
   * what makes granting access to a new starter possible at all - see
   * {@link CssApiService#assignUserRoles}. Their record carries only a username
   * until they first sign in, so they appear in the assignment listing without a
   * name or email until then.
   *
   * <p>Reports per role rather than failing whole: one district's role failing
   * should not discard the others that succeeded.
   */
  /**
   * As above, for a grant made by a person: refuses a self-grant and records the
   * result in FAM's audit trail.
   *
   * <p>The self-grant check lives here rather than in the controller, unlike the
   * other guards. It is a check on what the request contains rather than on who
   * the caller is, and putting it at the grant itself means no other caller can
   * reach {@link CssApiService} around it.
   *
   * <p>A null requester is the system path - a scheduled or internal grant with
   * nobody to self-grant to - and skips the check.
   *
   * <p>CSS keeps no history of who granted what to whom, so the audit write here
   * is the only place it is recorded. It happens after the assignment and
   * reflects what actually succeeded.
   */
  /**
   * The zone the expiry date is read in.
   *
   * <p>Somebody in Victoria choosing "30 September" means the end of that day
   * where they are, not wherever a pod happens to run. Fixed rather than taken
   * from the JVM so a container with a different clock cannot quietly shift
   * everybody's access by a day.
   */
  public static final ZoneId BC_ZONE = ZoneId.of("America/Vancouver");

  /**
   * Checks the date can be honoured before any of it is applied.
   *
   * <p>Both failures are refusals rather than warnings, and both are raised
   * before the first CSS call. A grant that half-applies is the bad case here:
   * the role lands and the expiry does not, so somebody keeps access they asked
   * to have taken away, and nothing on the screen says so.
   */
  private LocalDate requireGrantableExpiry(LocalDate expiresOn, List<String> targetRoles) {
    if (expiresOn == null) {
      return null;
    }

    LocalDate today = LocalDate.now(BC_ZONE);
    if (expiresOn.isBefore(today)) {
      throw FamHttpException.badRequest(
          ErrorCode.INVALID_REQUEST_PARAMETER,
          "The expiry date must be today or later. Access lasts to the end of the day chosen.");
    }

    // Keycloak caps a role name at 255 characters, and the sidecar carries the
    // granted name inside its own. A role scoped three ways can be long enough
    // that no expiry fits - better to say so than to grant without one.
    targetRoles.stream()
        .filter(roleName -> !CssRoleNaming.canCarryExpiry(roleName))
        .findFirst()
        .ifPresent(roleName -> {
          throw FamHttpException.badRequest(
              ErrorCode.INVALID_REQUEST_PARAMETER,
              "This role's name is too long to carry an expiry date (%d characters, and the "
                  .formatted(roleName.length())
                  + "expiry needs %d more). Grant it without one, or narrow the scope."
                      .formatted(CssRoleNaming.EXPIRY_PREFIX.length() + 11));
        });

    return expiresOn;
  }

  public List<CssUserRoleAssignmentResult> assignUserRoles(
      int integrationId, String environment, CssUserRoleAssignmentRequest request,
      Requester requester) {

    authorizationService.forbidSelfGrant(requester, request.userGuid(), environment);

    // A Business BCeID administrator may only grant within their own
    // organisation. Checked here rather than in the controller for the same
    // reason as the self-grant rule: it is a check on who the request names, and
    // at the grant itself no other caller can reach CSS around it.
    targetOrganizationGuard.requireSameOrganization(
        requester, apiInstanceEnvResolver.resolveDirectory(environment),
        request.userType(), request.userGuid());

    String username;
    try {
      FamProperties.Integration.Css css = famProperties.integration().css();
      username = CssRoleNaming.buildUsername(request.userGuid(), request.userType(),
          css.idpAliases().idir(), css.idpAliases().bceidBusiness());
    } catch (IllegalArgumentException e) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER, e.getMessage());
    }

    List<String> targetRoles = resolveTargetRoles(request);

    // After scope has been applied, so a delegation for one district does not
    // authorise another. A requester with no delegation covering every role here
    // is refused outright rather than granted the subset they may.
    authorizationService.requireGrantableRoles(
        requester, integrationId, environment, targetRoles);

    LocalDate expiresOn = requireGrantableExpiry(request.expiresOn(), targetRoles);

    List<CssRoleDto> definedRoles = cssApiService.getRoles(integrationId, environment);
    Set<String> existing = new HashSet<>();
    definedRoles.forEach(role -> existing.add(role.name()));

    /*
      What this person already holds, read before anything is assigned - after
      the assignment every role looks newly held.

      Only the notification uses it. The grant itself goes ahead either way:
      assigning a role somebody has is a no-op in CSS, and re-granting is how an
      expiry is changed, so refusing here would break a supported operation to
      prevent nothing.
    */
    Set<String> alreadyHeld = rolesHeldBy(
        integrationId, environment, request.userGuid(), request.userType());

    List<CssUserRoleAssignmentResult> results = new ArrayList<>();
    List<String> assignable = new ArrayList<>();
    // Held apart from `assignable` only so the result matching below stays about
    // roles somebody asked for. They are assigned in the same call.
    List<String> expirySidecars = new ArrayList<>();

    for (String roleName : targetRoles) {
      try {
        boolean created = false;
        if (!existing.contains(roleName)) {
          cssApiService.createRole(integrationId, environment, roleName);
          created = true;
        }

        /*
          Prepared in the same breath as the role it governs, and inside the same
          try. A role assigned without its expiry is access that outlives what
          was asked for and says nothing about it, so if the sidecar cannot be
          made, the role is not assigned either.
        */
        if (expiresOn != null) {
          String sidecar = CssRoleNaming.buildExpiryRoleName(expiresOn, roleName);
          if (!existing.contains(sidecar)) {
            cssApiService.createRole(integrationId, environment, sidecar);
          }
          expirySidecars.add(sidecar);
        }

        assignable.add(roleName);
        results.add(new CssUserRoleAssignmentResult(
            roleName, created, false, null, EmailSendingStatus.NOT_REQUIRED));
      } catch (Exception e) {
        log.warn("Could not create CSS role {}: {}", roleName, e.getMessage());
        results.add(CssUserRoleAssignmentResult.failed(roleName, e.getMessage()));
      }
    }

    if (assignable.isEmpty()) {
      return results;
    }

    List<String> toAssign = new ArrayList<>(assignable);
    toAssign.addAll(expirySidecars);

    // One call assigns every role that was successfully prepared, so this either
    // succeeds for all of them or fails for all of them.
    try {
      cssApiService.assignUserRoles(integrationId, environment, username, toAssign);
      results.replaceAll(result -> assignable.contains(result.roleName())
          ? new CssUserRoleAssignmentResult(result.roleName(), result.roleCreated(), true, null,
              EmailSendingStatus.NOT_REQUIRED)
          : result);
    } catch (Exception e) {
      log.warn("Could not assign CSS roles to {}: {}", username, e.getMessage());
      results.replaceAll(result -> assignable.contains(result.roleName())
          ? new CssUserRoleAssignmentResult(
              result.roleName(), result.roleCreated(), false, e.getMessage(),
              EmailSendingStatus.NOT_REQUIRED)
          : result);
    }

    /*
      A role has one expiry, so any other marker for it is stale.

      Re-granting a role somebody already holds is how its expiry is changed -
      the assignment itself is unchanged, only the marker beside it. Left in
      place, the old marker would still be found by the sweep and would take the
      access away on the old date, silently overriding what was just asked for.
    */
    if (expiresOn != null) {
      clearStaleExpiryMarkers(integrationId, environment, username, assignable, expiresOn);
    }

    log.debug("CSS assignment for {}: {}", username, results);

    /*
      Tell the user what they were given - and only what they were given.

      Upstream sent this from the grant path too; it reports its own outcome on
      each result rather than failing the grant, so a mail relay being down does
      not look like a failed grant.

      Roles the person already held are left out of the announcement. Re-granting
      is how an expiry is changed and how a partly-failed run is retried, and
      both are routine; emailing "you have been granted access" each time tells
      somebody about a change that did not happen to them. Nothing is emailed at
      all when every role in the request was already held.

      The read is best effort - see rolesHeldBy - so an outage means the email is
      sent as it always was, which is the safe direction to fail in.
    */
    /*
      The person granting can also turn the notification off for this grant -
      see CssUserRoleAssignmentRequest.notifyUser. Suppressing it leaves the
      grant and its audit row exactly as they were; only the mail is skipped, and
      the results say NOT_REQUIRED, which is what they already said for a grant
      with no address to send to.
    */
    Set<String> announceable = request.shouldNotifyUser()
        ? new HashSet<String>(assignable)
        : new HashSet<String>();
    announceable.removeAll(alreadyHeld);

    /*
      How each role reads in the email: its short name if it has one, otherwise
      its description, otherwise the code. The short name is what the pills and
      the pickers show, so the email calls a role what the screens call it.

      Both come from sidecar roles already in the list read above, so naming them
      costs no extra call to CSS.
    */
    Map<String, String> roleNames = new HashMap<>(
        sidecarText(definedRoles, CssRoleNaming::parseDescription));
    roleNames.putAll(sidecarText(definedRoles, CssRoleNaming::parseLabel));

    List<CssUserRoleAssignmentResult> announced =
        accessGrantedEmailService.notifyGranted(
            request.targetUserEmail(),
            applicationLabel(integrationId, environment),
            roleNames,
            results.stream()
                .filter(result -> announceable.contains(result.roleName()))
                .toList());

    Map<String, CssUserRoleAssignmentResult> withEmailStatus = announced.stream()
        .collect(java.util.stream.Collectors.toMap(
            CssUserRoleAssignmentResult::roleName, result -> result, (first, second) -> first));
    results.replaceAll(result ->
        withEmailStatus.getOrDefault(result.roleName(), result));

    auditWriteService.storeCssGranted(
        requester, request.userGuid(), request.userType(),
        integrationId, environment, request.roleName(), results, request.comment());

    return results;
  }

  /**
   * Take a role away from a user.
   *
   * <p>Guarded exactly as granting is, and for the same reasons: a requester may
   * not alter their own access, and a Business BCeID administrator may only act
   * on their own organisation. Removing access is not the safer direction - it
   * locks people out - so it is not the looser one either.
   *
   * <p><b>The role is not deleted</b>, only the assignment. The role stays
   * defined on the integration so it can be granted again, which is also why
   * scope-specific roles accumulate.
   *
   * <p>CSS keeps no history of what it removed, so the audit record written here
   * is the only trace that the user ever held it.
   */
  public void revokeUserRole(
      int integrationId, String environment, CssUserRoleRevokeRequest request,
      Requester requester) {

    authorizationService.forbidSelfGrant(requester, request.userGuid(), environment);
    targetOrganizationGuard.requireSameOrganization(
        requester, apiInstanceEnvResolver.resolveDirectory(environment),
        request.userType(), request.userGuid());

    String username;
    try {
      FamProperties.Integration.Css css = famProperties.integration().css();
      username = CssRoleNaming.buildUsername(request.userGuid(), request.userType(),
          css.idpAliases().idir(), css.idpAliases().bceidBusiness());
    } catch (IllegalArgumentException e) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER, e.getMessage());
    }

    // The concrete role CSS holds, which the listing split into a base role and
    // a scope to display it.
    // Rebuilt from every scope the request names. A compound role revoked with
    // only one of its scopes would name a role that does not exist, and the
    // removal would quietly do nothing.
    List<String> cssRoleNames = scopedRoleNames(request.roleName(), request.scopes());
    if (cssRoleNames.size() != 1) {
      throw FamHttpException.badRequest(ErrorCode.INVALID_REQUEST_PARAMETER,
          "A revocation names exactly one role; give one value per scope.");
    }
    String cssRoleName = cssRoleNames.get(0);

    // Revoking is delegated the same way granting is: taking a role away is as
    // much a change to somebody's access as giving it, and legacy checked both.
    authorizationService.requireGrantableRoles(
        requester, integrationId, environment, List.of(cssRoleName));

    cssApiService.removeUserRole(integrationId, environment, username, cssRoleName);

    /*
      And the expiry marker with it.

      Left behind it is a role the person still holds that means nothing: it
      reaches their token, and the sweep finds it every half hour, tries to
      remove access that has already gone, fails, and keeps the marker for next
      time - for ever.
    */
    clearStaleExpiryMarkers(
        integrationId, environment, username, List.of(cssRoleName), null);

    log.info("Revoked {} from {} on integration {} ({}).",
        cssRoleName, username, integrationId, environment);

    // After the removal and only for what was actually removed.
    auditWriteService.storeCssRevoked(
        requester, request.userGuid(), request.userType(),
        integrationId, environment, request.roleName(), List.of(cssRoleName),
        request.comment());
  }

  /**
   * Removes expiry markers this person holds for these roles, except the current one.
   *
   * <p>Best effort. The access itself is already correct by the time this runs,
   * and failing the whole operation to tidy a marker would turn a successful
   * grant into a reported failure. A marker left behind is swept up on the next
   * pass through here.
   *
   * @param keep the date whose marker should survive, or null to remove them all
   */
  private void clearStaleExpiryMarkers(
      int integrationId, String environment, String username,
      List<String> roleNames, java.time.LocalDate keep) {

    try {
      for (CssRoleDto held : cssApiService.getUserRoles(integrationId, environment, username)) {
        CssRoleNaming.parseExpiry(held.name())
            .filter(expiry -> roleNames.contains(expiry.roleName()))
            .filter(expiry -> keep == null || !expiry.expiresOn().equals(keep))
            .ifPresent(expiry -> {
              try {
                cssApiService.removeUserRole(
                    integrationId, environment, username, held.name());
              } catch (Exception e) {
                log.warn("Could not remove stale expiry marker {} from {}: {}",
                    held.name(), username, e.getMessage());
              }
            });
      }
    } catch (Exception e) {
      log.warn("Could not read {}'s roles to tidy expiry markers: {}",
          username, e.getMessage());
    }
  }

  /**
   * How the application is named to a user in a notification.
   *
   * <p>Its own name - {@code FREP (DEV)} - not {@code integration 6583 (DEV)},
   * which was what the recipient used to be told. An integration id is FAM's
   * internal handle on an application; the person being emailed has no way to
   * turn it into the thing they have just been given access to, and no reason to
   * have to.
   *
   * <p>An earlier note here said the project name would read better but cost a
   * CSS round trip per grant. It costs one per minute:
   * {@link CssNameSnapshot} already memoises exactly this lookup for the audit
   * trail, and a bulk upload writing a thousand rows asks once. The objection
   * was true of an uncached read and outlived the cache that answered it.
   *
   * <p>Falls back to the old wording when CSS cannot be reached. It reads badly,
   * but it is true and it still identifies the application to an administrator
   * the recipient might forward it to - better than a subject line naming
   * nothing at all.
   */
  private String applicationLabel(int integrationId, String environment) {
    return cssNameSnapshot.applicationName(integrationId, environment)
        .filter(name -> !name.isBlank())
        .orElseGet(() -> "integration %d (%s)".formatted(integrationId,
            environment == null ? "" : environment.toUpperCase(java.util.Locale.ROOT)));
  }

  /**
   * What a role is called on screen, for an email: its short name, then its
   * description, then its code.
   *
   * <p>Best effort. The appointment has already been made by the time this is
   * asked, so a failed read names the role by its code rather than failing
   * anything.
   */
  private String roleDisplayName(int integrationId, String environment, String roleName) {
    try {
      List<CssRoleDto> roles = cssApiService.getRoles(integrationId, environment);
      Map<String, String> names = new HashMap<>(
          sidecarText(roles, CssRoleNaming::parseDescription));
      names.putAll(sidecarText(roles, CssRoleNaming::parseLabel));
      String name = names.get(roleName);
      return name == null || name.isBlank() ? roleName : name;
    } catch (RuntimeException e) {
      log.debug("Could not read role names for the welcome email: {}", e.getMessage());
      return roleName;
    }
  }

  private static List<String> resolveTargetRoles(CssUserRoleAssignmentRequest request) {
    return scopedRoleNames(request.roleName(), request.scopes());
  }

  /**
   * Every user/role assignment in an integration, one row per pair.
   *
   * <p>Fans out over every role - see the class note on cost. Scope is recovered
   * by parsing the role name, the only place it is recorded.
   */
  /** One person's hold on one fully-named role, which is what a sidecar governs. */
  private record ExpiryKey(String username, String grantedRoleName) {}

  /**
   * Reads every live expiry on this integration, by who holds it and for what.
   *
   * <p>Malformed sidecars are skipped rather than guessed at: the name is the
   * whole record, so one that cannot be read is one FAM must not act on - here
   * or in the sweep that removes access.
   */
  private Map<ExpiryKey, LocalDate> readExpiries(
      int integrationId, String environment, List<CssRoleDto> roles) {

    Map<String, CssRoleNaming.RoleExpiry> sidecars = new LinkedHashMap<>();
    for (CssRoleDto role : roles) {
      CssRoleNaming.parseExpiry(role.name())
          .ifPresent(expiry -> sidecars.put(role.name(), expiry));
    }

    Map<String, List<CssApiService.CssUserDto>> holders =
        usersByRole(integrationId, environment, sidecars.keySet());

    Map<ExpiryKey, LocalDate> expiries = new HashMap<>();
    for (Map.Entry<String, CssRoleNaming.RoleExpiry> sidecar : sidecars.entrySet()) {
      CssRoleNaming.RoleExpiry expiry = sidecar.getValue();
      for (CssApiService.CssUserDto user : holders.get(sidecar.getKey())) {
        // Earliest wins if somebody somehow holds two for the same role: the
        // grant that ends soonest is the honest answer to "until when".
        expiries.merge(
            new ExpiryKey(user.username(), expiry.roleName()),
            expiry.expiresOn(),
            (a, b) -> a.isBefore(b) ? a : b);
      }
    }
    return expiries;
  }

  /**
   * Who holds each of these roles.
   *
   * @return every requested role, in the order given, mapped to its holders
   */
  private Map<String, List<CssApiService.CssUserDto>> usersByRole(
      int integrationId, String environment, Collection<String> roleNames) {

    /*
        Served from RoleMembershipCache where it can be, which is what keeps a
        large application's table to a few seconds: only roles never read, or
        read too long ago to show, wait on CSS. Roles shown from a stale entry
        are refreshed after the answer goes back, so the next visit is current.
    */
    Map<String, List<CssApiService.CssUserDto>> cached = new LinkedHashMap<>();
    List<String> missing = new ArrayList<>();
    List<String> stale = new ArrayList<>();

    for (String roleName : roleNames) {
      Optional<RoleMembershipCache.Cached> hit =
          roleMembershipCache.lookup(integrationId, environment, roleName);
      if (hit.isEmpty()) {
        missing.add(roleName);
        continue;
      }
      cached.put(roleName, hit.get().users());
      if (!hit.get().fresh()) {
        stale.add(roleName);
      }
    }

    Map<String, List<CssApiService.CssUserDto>> read =
        readUsersByRole(integrationId, environment, missing);

    if (!stale.isEmpty()) {
      refreshInBackground(integrationId, environment, stale);
    }

    Map<String, List<CssApiService.CssUserDto>> holders = new LinkedHashMap<>();
    for (String roleName : roleNames) {
      holders.put(roleName, read.containsKey(roleName) ? read.get(roleName) : cached.get(roleName));
    }
    return holders;
  }

  /**
   * Re-read roles shown from stale entries, after the listing has answered.
   *
   * <p>One refresh per application at a time: a table opened by five people at
   * once should not become five copies of the same fan-out. A refresh that fails
   * leaves the stale entries where they are, to be tried again next visit.
   */
  private void refreshInBackground(
      int integrationId, String environment, List<String> roleNames) {

    if (!roleMembershipCache.tryBeginRefresh(integrationId, environment)) {
      return;
    }
    Thread.ofVirtual().name("css-membership-refresh-" + integrationId).start(() -> {
      try {
        readUsersByRole(integrationId, environment, roleNames);
        log.debug("Refreshed {} stale role membership(s) for {} ({}).",
            roleNames.size(), integrationId, environment);
      } catch (RuntimeException e) {
        log.warn("Background refresh of role membership for {} ({}) failed: {}",
            integrationId, environment, e.getMessage());
      } finally {
        roleMembershipCache.endRefresh(integrationId, environment);
      }
    });
  }

  /**
   * Who holds each of these roles, read from CSS a few at a time, and
   * remembered in {@link RoleMembershipCache} as each answer arrives.
   *
   * <p>CSS answers membership only per role, so a listing costs one request per
   * role; those requests are independent and spend their time waiting on CSS.
   * Virtual threads carry the waits and the semaphore bounds the load.
   *
   * <p>All or nothing, as the one-at-a-time version was: a role that could not
   * be read would otherwise be a role whose holders silently vanish from the
   * table. The first failure stops the reads that have not started and is
   * rethrown as it was raised.
   *
   * @return every requested role, in the order given, mapped to its holders
   */
  private Map<String, List<CssApiService.CssUserDto>> readUsersByRole(
      int integrationId, String environment, Collection<String> roleNames) {

    return readConcurrently(roleNames, roleName -> {
      long started = roleMembershipCache.beginRead();
      List<CssApiService.CssUserDto> users =
          cssApiService.getUsersWithRole(integrationId, environment, roleName);
      roleMembershipCache.store(integrationId, environment, roleName, users, started);
      return users;
    });
  }

  /**
   * One membership read per role, {@link #ROLE_READ_CONCURRENCY} at a time.
   *
   * <p>Shared by the users listing and the administrator rosters so the bound
   * and the all-or-nothing failure rule cannot drift between them. The first
   * failure stops the reads that have not started and is rethrown as raised.
   *
   * @return every requested role, in the order given, mapped to its holders
   */
  private Map<String, List<CssApiService.CssUserDto>> readConcurrently(
      Collection<String> roleNames,
      Function<String, List<CssApiService.CssUserDto>> reader) {

    Map<String, List<CssApiService.CssUserDto>> holders = new LinkedHashMap<>();
    if (roleNames.isEmpty()) {
      return holders;
    }

    Semaphore permits = new Semaphore(ROLE_READ_CONCURRENCY);
    Map<String, Future<List<CssApiService.CssUserDto>>> pending = new LinkedHashMap<>();

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (String roleName : roleNames) {
        pending.put(roleName, executor.submit(() -> {
          permits.acquire();
          try {
            return reader.apply(roleName);
          } finally {
            permits.release();
          }
        }));
      }

      for (Map.Entry<String, Future<List<CssApiService.CssUserDto>>> read : pending.entrySet()) {
        try {
          holders.put(read.getKey(), read.getValue().get());
        } catch (ExecutionException e) {
          executor.shutdownNow();
          if (e.getCause() instanceof RuntimeException cause) {
            throw cause;
          }
          throw new IllegalStateException("Reading role membership failed.", e.getCause());
        } catch (InterruptedException e) {
          executor.shutdownNow();
          Thread.currentThread().interrupt();
          throw new IllegalStateException("Interrupted while reading role membership.", e);
        }
      }
    }
    return holders;
  }

  /** A side read's answer, its failure rethrown as it was raised. */
  private static <T> T await(Future<T> read) {
    try {
      return read.get();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException cause) {
        throw cause;
      }
      throw new IllegalStateException("A listing read failed.", e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while reading a listing.", e);
    }
  }

  public List<CssUserRoleRowDto> getUserRoleAssignments(
      int integrationId, String environment, Requester requester) {

    // Before anything is read: drops whatever another pod has changed since this
    // one last looked, so a grant made a moment ago is never shown missing.
    roleMembershipCache.syncWithAuditTrail(integrationId, environment);

    List<CssRoleDto> roles = cssApiService.getRoles(integrationId, environment);

    // Viewing FAM itself shows only FAM's own access, not the bookkeeping it
    // keeps about every other application. See #administersAnotherApplication.
    boolean viewingFam = isOwnIntegration(integrationId, configuredOwnIntegrationId());

    if (roles.size() > FAN_OUT_WARN_THRESHOLD) {
      log.warn("Reading assignments for integration {} ({}) needs {} requests, one per role. "
          + "Scope-specific roles are never removed, so this grows with every scope value "
          + "ever granted.", integrationId, environment, roles.size());
    }

    Map<String, String> displayNames = sidecarText(roles, CssRoleNaming::parseLabel);

    /*
      Who holds an expiry, and until when.

      One request per expiry sidecar, which is one per distinct (date, role)
      pair actually in use - and none at all until somebody grants with an
      expiry. Keyed on the full granted name rather than the base role, because
      that is what a sidecar governs: the same role expiring on different days
      for two districts is two sidecars.
    */
    Map<ExpiryKey, LocalDate> expiries = readExpiries(integrationId, environment, roles);

    List<String> listed = new ArrayList<>();
    for (CssRoleDto role : roles) {
      // A sidecar holds a description and is granted to nobody. Skipping it saves
      // a request, and means a row could never appear for one if somebody
      // assigned it by hand in the CSS console.
      if (CssRoleNaming.isSidecarRole(role.name())) {
        continue;
      }

      // Skipped before the per-role request, so the fan-out shrinks with them.
      if (viewingFam && administersAnotherApplication(role.name())) {
        continue;
      }

      listed.add(role.name());
    }

    Map<String, List<CssApiService.CssUserDto>> holders =
        usersByRole(integrationId, environment, listed);

    // Parsed once per role, and only the roles somebody holds: a scope nobody
    // was granted is never shown, so naming its organisation would be a wasted
    // lookup.
    Map<String, CssRoleNaming.ScopedRoleName> parsedRoles = new LinkedHashMap<>();
    for (String roleName : listed) {
      if (!holders.get(roleName).isEmpty()) {
        parsedRoles.put(roleName, CssRoleNaming.parse(roleName));
      }
    }
    Map<String, String> clientNames = resolveClientNames(parsedRoles.values(), environment);

    List<CssUserRoleRowDto> rows = new ArrayList<>();
    for (Map.Entry<String, CssRoleNaming.ScopedRoleName> entry : parsedRoles.entrySet()) {
      String roleName = entry.getKey();
      CssRoleNaming.ScopedRoleName parsed = entry.getValue();

      for (CssApiService.CssUserDto user : holders.get(roleName)) {

        rows.add(new CssUserRoleRowDto(
            user.displayUsername(),
            CssRoleNaming.guidFromUsername(user.username()).orElse(null),
            CssRoleNaming.domainFromUsername(user.username()).orElse(null),
            user.firstName(),
            user.lastName(),
            user.email(),
            parsed.baseRoleName(),
            displayNames.get(parsed.baseRoleName()),
            scopesOf(parsed, clientNames),
            expiries.get(new ExpiryKey(user.username(), roleName))));
      }
    }

    log.debug("Returning {} assignment row(s) from {} role(s) for integration {} ({}).",
        rows.size(), roles.size(), integrationId, environment);

    // Two things happen here, both requester-dependent: a Business BCeID
    // administrator sees only their own organisation's BCeID users, and rows CSS
    // could not name are resolved against the directory.
    return assignmentVisibilityService.visibleTo(
        requester, apiInstanceEnvResolver.resolveDirectory(environment), rows);
  }
}
