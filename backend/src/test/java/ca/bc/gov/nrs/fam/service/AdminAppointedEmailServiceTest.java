package ca.bc.gov.nrs.fam.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ca.bc.gov.nrs.fam.constants.EmailSendingStatus;
import ca.bc.gov.nrs.fam.integration.EmailService;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.io.ClassPathResource;

/**
 * The welcome a new application or delegated administrator receives, with their
 * guide attached.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("AdminAppointedEmailService")
class AdminAppointedEmailServiceTest {

  private static final String EMAIL = "jane@gov.bc.ca";

  @Mock private EmailService emailService;
  @InjectMocks private AdminAppointedEmailService service;

  private void configured(boolean sendSucceeds) {
    when(emailService.isConfigured()).thenReturn(true);
    when(emailService.send(any(), anyString(), anyString(), any())).thenReturn(sendSucceeds);
  }

  private record Sent(String subject, String body, EmailService.Attachment attachment) {}

  private Sent captureSent() {
    ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<EmailService.Attachment> attachment =
        ArgumentCaptor.forClass(EmailService.Attachment.class);
    verify(emailService).send(
        org.mockito.ArgumentMatchers.eq(List.of(EMAIL)),
        subject.capture(), body.capture(), attachment.capture());
    return new Sent(subject.getValue(), body.getValue(), attachment.getValue());
  }

  @ParameterizedTest
  @ValueSource(strings = {
      AdminAppointedEmailService.APP_ADMIN_GUIDE,
      AdminAppointedEmailService.DELEGATED_ADMIN_GUIDE})
  @DisplayName("both guides are packaged into the jar")
  void guidesArePackaged(String path) {
    // The backend image is built from backend/ alone, so a guide that was only
    // built into frontend/public would leave every welcome without it.
    assertThat(new ClassPathResource(path).exists())
        .as("%s - run `npm run guides:build` in frontend/", path)
        .isTrue();
  }

  @Test
  @DisplayName("welcomes an application administrator with their guide attached")
  void applicationAdminWelcome() {
    configured(true);

    assertThat(service.notifyApplicationAdmin(EMAIL, "FREP"))
        .isEqualTo(EmailSendingStatus.SENT_TO_EMAIL_SERVICE_SUCCESS);

    Sent sent = captureSent();
    assertThat(sent.subject()).isEqualTo("You are now an application administrator of FREP");
    assertThat(sent.body()).contains("application administrator of FREP");
    assertThat(sent.attachment().filename()).isEqualTo("fam-app-admin-guide.pdf");
    assertThat(sent.attachment().contentType()).isEqualTo("application/pdf");
  }

  @Test
  @DisplayName("welcomes a delegated administrator with their guide, naming what they may grant")
  void delegatedAdminWelcome() {
    configured(true);

    service.notifyDelegatedAdmin(EMAIL, "FREP", "Editor", List.of("DCC", "DKA"));

    Sent sent = captureSent();
    assertThat(sent.subject()).isEqualTo("You are now a delegated administrator of FREP");
    assertThat(sent.body())
        .contains("grant the Editor role to users in:")
        .contains("  - DCC\n")
        .contains("  - DKA\n");
    assertThat(sent.attachment().filename()).isEqualTo("fam-delegated-admin-guide.pdf");
  }

  @Test
  @DisplayName("an unscoped delegation lists nothing it is limited to")
  void unscopedDelegation() {
    configured(true);

    service.notifyDelegatedAdmin(EMAIL, "FREP", "Viewer", List.of());

    assertThat(captureSent().body())
        .contains("grant the Viewer role to users.")
        .doesNotContain("users in:");
  }

  @Test
  @DisplayName("sends nothing, and says so, when there is no address")
  void noAddress() {
    when(emailService.isConfigured()).thenReturn(true);

    assertThat(service.notifyApplicationAdmin("  ", "FREP"))
        .isEqualTo(EmailSendingStatus.NOT_REQUIRED);
    assertThat(service.notifyDelegatedAdmin(null, "FREP", "Editor", List.of()))
        .isEqualTo(EmailSendingStatus.NOT_REQUIRED);
    verify(emailService, never()).send(any(), anyString(), anyString(), any());
  }

  @Test
  @DisplayName("sends nothing when email is not configured")
  void notConfigured() {
    when(emailService.isConfigured()).thenReturn(false);

    assertThat(service.notifyApplicationAdmin(EMAIL, "FREP"))
        .isEqualTo(EmailSendingStatus.NOT_REQUIRED);
    verify(emailService, never()).send(any(), anyString(), anyString(), any());
  }

  @Test
  @DisplayName("reports a failed send rather than raising it")
  void failureIsReported() {
    configured(false);
    assertThat(service.notifyApplicationAdmin(EMAIL, "FREP"))
        .isEqualTo(EmailSendingStatus.SENT_TO_EMAIL_SERVICE_FAILURE);

    when(emailService.send(any(), anyString(), anyString(), any()))
        .thenThrow(new IllegalStateException("boom"));
    assertThat(service.notifyDelegatedAdmin(EMAIL, "FREP", "Editor", List.of()))
        .isEqualTo(EmailSendingStatus.SENT_TO_EMAIL_SERVICE_FAILURE);
  }
}
