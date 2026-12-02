package ca.bc.gov.nrs.fam.service;

import ca.bc.gov.nrs.fam.constants.EmailSendingStatus;
import ca.bc.gov.nrs.fam.integration.EmailService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

/**
 * Welcomes a new administrator, with their how-to guide attached.
 *
 * <p>Upstream emailed a new delegated administrator from
 * {@code access_control_privilege_service.send_email_notification}, and had a
 * template set aside for application administrators that it never got round to
 * sending. This sends both: one message per tier, each carrying the guide for
 * that tier - the same PDF the How-to guide menu item serves.
 *
 * <p>The guides are bundled into the jar under {@code guides/} by
 * {@code frontend/scripts/build-guides.mjs}, which writes each PDF to the
 * frontend and to the backend together. The backend's image is built from
 * {@code backend/} alone, so it cannot reach the frontend's copy.
 *
 * <p>Like {@link AccessGrantedEmailService}, it never throws: the appointment has
 * already happened, and a mail relay being down does not undo it.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminAppointedEmailService {

  static final String APP_ADMIN_GUIDE = "guides/fam-app-admin-guide.pdf";
  static final String DELEGATED_ADMIN_GUIDE = "guides/fam-delegated-admin-guide.pdf";

  private static final String PDF = "application/pdf";

  private final EmailService emailService;

  /**
   * Tell somebody they now administer an application.
   *
   * @param targetUserEmail where to send it; blank sends nothing
   * @param applicationName what the application is called
   */
  public EmailSendingStatus notifyApplicationAdmin(
      String targetUserEmail, String applicationName) {

    String body = "You have been made an application administrator of "
        + applicationName + " in Forest Access Management (FAM).\n\n"
        + "You can now grant and remove any of " + applicationName + "'s roles, "
        + "and appoint delegated administrators to grant them on your behalf.\n\n"
        + "A guide to doing that in FAM is attached.\n\n"
        + FOOTER;

    return send(targetUserEmail,
        "You are now an application administrator of " + applicationName,
        body, APP_ADMIN_GUIDE);
  }

  /**
   * Tell somebody they may now grant one role of an application.
   *
   * @param targetUserEmail where to send it; blank sends nothing
   * @param applicationName what the application is called
   * @param roleName what the role is called, as the screens show it
   * @param scopeValues what the delegation is limited to - districts, forest
   *     clients and so on - or empty for a role that is not scoped
   */
  public EmailSendingStatus notifyDelegatedAdmin(
      String targetUserEmail, String applicationName, String roleName,
      List<String> scopeValues) {

    StringBuilder body = new StringBuilder()
        .append("You have been made a delegated administrator of ")
        .append(applicationName).append(" in Forest Access Management (FAM).\n\n");

    if (scopeValues == null || scopeValues.isEmpty()) {
      body.append("You can now grant the ").append(roleName).append(" role to users.\n\n");
    } else {
      // Listed, not summarised: a delegation authorises exactly these and nothing
      // else, and someone reading "for your district" would not know which.
      body.append("You can now grant the ").append(roleName)
          .append(" role to users in:\n\n");
      scopeValues.forEach(value -> body.append("  - ").append(value).append("\n"));
      body.append("\n");
    }

    body.append("A guide to doing that in FAM is attached.\n\n").append(FOOTER);

    return send(targetUserEmail,
        "You are now a delegated administrator of " + applicationName,
        body.toString(), DELEGATED_ADMIN_GUIDE);
  }

  private static final String FOOTER =
      "This is an automated message from Forest Access Management. "
          + "If you were not expecting it, contact your application administrator.\n";

  private EmailSendingStatus send(
      String targetUserEmail, String subject, String body, String guidePath) {

    if (!emailService.isConfigured()
        || targetUserEmail == null || targetUserEmail.isBlank()) {
      // Nothing to send with, or nobody to send to. Neither is a failure of the
      // appointment, and a retry would not change either.
      return EmailSendingStatus.NOT_REQUIRED;
    }

    try {
      boolean sent = emailService.send(
          List.of(targetUserEmail), subject, body, guide(guidePath));
      return sent
          ? EmailSendingStatus.SENT_TO_EMAIL_SERVICE_SUCCESS
          : EmailSendingStatus.SENT_TO_EMAIL_SERVICE_FAILURE;
    } catch (Exception e) {
      log.warn("Could not welcome the new administrator: {}", e.getMessage());
      return EmailSendingStatus.SENT_TO_EMAIL_SERVICE_FAILURE;
    }
  }

  /**
   * The guide to attach, or null to send the welcome without it.
   *
   * <p>A missing guide is a packaging mistake, not a reason to leave a new
   * administrator unwelcomed - the guide is also on FAM's How-to guide menu. It
   * is logged loudly so the mistake is noticed; {@code AdminAppointedEmailServiceTest}
   * checks both are packaged so it should not reach a deployment.
   */
  private static EmailService.Attachment guide(String path) {
    ClassPathResource resource = new ClassPathResource(path);
    if (!resource.exists()) {
      log.error("The guide {} is not on the classpath; sending the welcome without it. "
          + "Run `npm run guides:build` in frontend/ and commit the result.", path);
      return null;
    }
    return new EmailService.Attachment(resource.getFilename(), PDF, resource);
  }
}
