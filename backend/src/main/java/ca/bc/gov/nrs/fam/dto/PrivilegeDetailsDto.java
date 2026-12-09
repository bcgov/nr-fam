package ca.bc.gov.nrs.fam.dto;

import ca.bc.gov.nrs.fam.constants.PrivilegeDetailsPermissionType;
import java.util.List;

/**
 * The privileges changed, stored as JSON on the audit row.
 *
 * <p>{@code roles} is populated for End User and Delegated Admin changes. Upstream
 * wrote Application Admin changes without it, having no role granularity, and
 * enforced that with a Pydantic validator; see {@link #isConsistent()}. FAM
 * records the {@code APP_ADMIN_<id>_<ENV>} role it assigned, so it may be either.
 */
import io.swagger.v3.oas.annotations.media.Schema;

public record PrivilegeDetailsDto(
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) PrivilegeDetailsPermissionType permissionType,
    List<PrivilegeDetailsRoleDto> roles) {

  /**
   * Whether roles are present or absent as the permission type requires.
   *
   * <p>Port of {@code check_roles_based_on_permission_type}.
   */
  public boolean isConsistent() {
    // Either shape is coherent for an application administrator: upstream wrote
    // no roles, FAM writes the one administrative role it assigned.
    return permissionType == PrivilegeDetailsPermissionType.APPLICATION_ADMIN
        || roles != null;
  }
}
