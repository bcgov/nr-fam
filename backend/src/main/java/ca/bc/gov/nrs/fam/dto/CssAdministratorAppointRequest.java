package ca.bc.gov.nrs.fam.dto;

import ca.bc.gov.nrs.fam.constants.UserType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Appoint or remove an application administrator.
 *
 * <p>Names a person and nothing else. Unlike {@link CssDelegatedAdminRequest}
 * there is no role and no scope, because an application administrator is
 * authorised over the application as a whole - that is the distinction between
 * the two tiers, and it shows up here as a smaller request.
 */
public record CssAdministratorAppointRequest(
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) @NotBlank String userGuid,

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) @NotNull UserType userType,

    /**
     * Where to send the welcome email, with the application administrator's
     * guide attached. Optional; blank sends nothing.
     *
     * <p>Supplied by the caller for the reason given on
     * {@link CssUserRoleAssignmentRequest#targetUserEmail()}: the user picker
     * already holds it. Read only when appointing an application administrator -
     * removing one, and the DevOps tier, which shares this request, send no email.
     */
    @Email(message = "target_user_email must be a valid email address")
    String targetUserEmail) {

  /** A request with no address to notify. */
  public CssAdministratorAppointRequest(String userGuid, UserType userType) {
    this(userGuid, userType, null);
  }
}
