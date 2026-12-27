package pl.fireacademy.api.user;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import pl.fireacademy.api.NotFoundException;
import pl.fireacademy.api.user.UserDtos.*;
import pl.fireacademy.domain.auth.AuthTokenRepository;
import pl.fireacademy.domain.auth.TokenType;
import pl.fireacademy.domain.user.User;
import pl.fireacademy.domain.user.UserRepository;
import pl.fireacademy.domain.user.UserRole;
import pl.fireacademy.infrastructure.i18n.MessageService;
import pl.fireacademy.infrastructure.security.JwtAuthenticationFilter;

import java.lang.reflect.Field;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private AuthTokenRepository authTokenRepository;
    @Mock private pl.fireacademy.domain.enrollment.EnrollmentErasureService enrollmentErasureService;
    @Mock private pl.fireacademy.infrastructure.mail.EnrollmentMailService enrollmentMailService;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private MessageService msg;
    @Mock private JwtAuthenticationFilter jwtAuthenticationFilter;
    @Mock private pl.fireacademy.infrastructure.storage.FileStorageService fileStorageService;
    @Mock private pl.fireacademy.config.AdminEmailConfig adminEmailConfig;
    @Mock private pl.fireacademy.infrastructure.security.PasswordPolicyValidator passwordPolicy;
    @Mock private TrainingEnrollmentService trainingEnrollmentService;
    @Mock private pl.fireacademy.api.trainingcalendar.TrainingPhotoService trainingPhotoService;

    @Mock private PasswordAttempts passwordAttempts;
    @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @InjectMocks private UserService service;

    private User user;
    private UUID userId;

    @BeforeEach
    void setUp() throws Exception {
        userId = UUID.randomUUID();
        user = new User("jan@test.com", "Jan", "Kowalski", "123456789");
        setId(user, userId);
        user.setPasswordHash("encoded-password");
        user.setRole(UserRole.USER);
        user.markEmailVerified();
        // The locked read returns whatever the test says the account looks like at that moment.
        lenient().when(userRepository.findByIdForUpdate(userId)).thenAnswer(call -> userRepository.findById(userId));
    }

    @Test
    void shouldGetCurrentUser() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        UserResponse result = service.getMe(userId);

        assertEquals("jan@test.com", result.email());
        assertEquals("Jan", result.firstName());
        assertEquals("USER", result.role());
        assertFalse(result.isAdmin());
        assertTrue(result.emailVerified());
        assertTrue(result.hasPassword());
        assertFalse(result.oauthLinked());
    }

    @Test
    void shouldThrowWhenUserNotFound() {
        when(userRepository.findById(userId)).thenReturn(Optional.empty());
        when(msg.get("error.user.not.found")).thenReturn("Nie znaleziono");

        assertThrows(NotFoundException.class, () -> service.getMe(userId));
    }

    @Test
    void shouldUpdateUserProfile() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(user)).thenReturn(user);

        UpdateUserRequest request = new UpdateUserRequest("Anna", "Nowak", "987654321");
        service.updateMe(userId, request);

        assertEquals("Anna", user.getFirstName());
        assertEquals("Nowak", user.getLastName());
        assertEquals("987654321", user.getPhone());
        verify(jwtAuthenticationFilter).evictUser(userId);
    }

    @Test
    void shouldChangePassword() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("OldPassword", "encoded-password")).thenReturn(true);
        when(passwordEncoder.encode("NewPassword123")).thenReturn("new-encoded");

        ChangePasswordRequest request = new ChangePasswordRequest("OldPassword", "NewPassword123");
        service.changePassword(userId, request);

        assertEquals("new-encoded", user.getPasswordHash());
        verify(jwtAuthenticationFilter).evictUser(userId);
    }

    @Test
    void shouldRevokeRefreshTokensWhenPasswordChanged() {
        // Given: a user securing a compromised account by changing their password
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("OldPassword", "encoded-password")).thenReturn(true);
        when(passwordEncoder.encode("NewPassword123")).thenReturn("new-encoded");

        // When
        service.changePassword(userId, new ChangePasswordRequest("OldPassword", "NewPassword123"));

        // Then: every refresh token dies with the old password, so a stolen session cannot survive it
        verify(authTokenRepository).deleteByUserIdAndTokenType(userId, TokenType.REFRESH_TOKEN);
        // And so does a reset link still waiting in the mailbox
        verify(authTokenRepository).deleteByUserIdAndTokenType(userId, TokenType.PASSWORD_RESET);
    }

    @Test
    void shouldRefuseTheChangeWhenThePasswordWasResetWhileItWasBeingChecked() throws Exception {
        // Given: between the check and the write, the owner reset the password by e-mail
        User afterReset = new User("jan@test.com", "Jan", "Kowalski", "123456789");
        setId(afterReset, userId);
        afterReset.setPasswordHash("hash-after-reset");
        when(userRepository.findById(userId)).thenReturn(Optional.of(user), Optional.of(afterReset));
        when(passwordEncoder.matches("OldPassword", "encoded-password")).thenReturn(true);
        when(passwordEncoder.encode("NewPassword123")).thenReturn("new-encoded");

        // When / Then: whoever knew only the old one must not overwrite it
        assertThrows(IllegalArgumentException.class,
            () -> service.changePassword(userId, new ChangePasswordRequest("OldPassword", "NewPassword123")));
        assertEquals("hash-after-reset", afterReset.getPasswordHash());
        verify(userRepository, never()).saveAndFlush(any());
    }

    /** Many guesses sent at once all pass the first check; the right one must not win once the others locked the account. */
    @Test
    void shouldRefuseTheChangeWhenTheAccountWasLockedWhileThePasswordWasBeingChecked() throws Exception {
        User locked = new User("jan@test.com", "Jan", "Kowalski", "123456789");
        setId(locked, userId);
        locked.setPasswordHash("encoded-password");
        for (int i = 0; i < 5; i++) locked.incrementFailedLoginAttempts();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user), Optional.of(locked));
        when(passwordEncoder.matches("OldPassword", "encoded-password")).thenReturn(true);
        when(passwordEncoder.encode("NewPassword123")).thenReturn("new-encoded");
        when(msg.get(eq("auth.login.locked"), any())).thenReturn("Konto zablokowane");

        assertThrows(IllegalStateException.class,
            () -> service.changePassword(userId, new ChangePasswordRequest("OldPassword", "NewPassword123")));
        assertEquals("encoded-password", locked.getPasswordHash());
        assertTrue(locked.isAccountLocked());
    }

    @Test
    void shouldThrowWhenChangingPasswordForOAuthUser() {
        user.setPasswordHash(null);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(msg.get("user.password.oauth")).thenReturn("OAuth user");

        assertThrows(IllegalStateException.class,
            () -> service.changePassword(userId, new ChangePasswordRequest("old", "new12345")));
    }

    @Test
    void shouldThrowWhenCurrentPasswordInvalid() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrong", "encoded-password")).thenReturn(false);
        when(passwordAttempts.recordFailure(userId)).thenReturn(user);
        when(msg.get("user.password.invalid")).thenReturn("Nieprawidłowe hasło");

        assertThrows(IllegalArgumentException.class,
            () -> service.changePassword(userId, new ChangePasswordRequest("wrong", "new12345")));
    }

    private static pl.fireacademy.domain.enrollment.EnrollmentErasureService.ErasureResult erasure(
            int freed, int anonymized, java.util.List<pl.fireacademy.domain.event.Event> freedEvents) {
        return new pl.fireacademy.domain.enrollment.EnrollmentErasureService.ErasureResult(freed, anonymized, freedEvents);
    }

    @Test
    void shouldDeleteAccountWithPasswordVerification() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("Password123", "encoded-password")).thenReturn(true);
        when(enrollmentErasureService.eraseForUser(userId)).thenReturn(erasure(0, 0, java.util.List.of()));

        service.deleteMe(userId, new DeleteAccountRequest("Password123"));

        verify(authTokenRepository).deleteAllByUserId(userId);
        verify(userRepository).deleteById(userId);
    }

    @Test
    void shouldAnonymizeEnrollmentsBeforeDeletingAccount() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("Password123", "encoded-password")).thenReturn(true);
        when(enrollmentErasureService.eraseForUser(userId)).thenReturn(erasure(0, 0, java.util.List.of()));

        service.deleteMe(userId, new DeleteAccountRequest("Password123"));

        // GDPR: erasing enrollments (delete future, anonymize past) MUST run before account deletion —
        // after the user is deleted the FK nulls user_id and the enrollments can no longer be found.
        var order = inOrder(enrollmentErasureService, userRepository);
        order.verify(enrollmentErasureService).eraseForUser(userId);
        order.verify(userRepository).deleteById(userId);
    }

    @Test
    void shouldDeleteOAuthAccountWithoutPassword() {
        user.setPasswordHash(null);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(enrollmentErasureService.eraseForUser(userId)).thenReturn(erasure(0, 0, java.util.List.of()));

        service.deleteMe(userId, new DeleteAccountRequest(null));

        verify(authTokenRepository).deleteAllByUserId(userId);
        verify(userRepository).deleteById(userId);
        // The organizer always gets an account-deletion notification — here without a list of freed spots.
        verify(enrollmentMailService).sendAccountSelfDeletedNotification(
                eq(user.getFullName()), eq(user.getEmail()), argThat(java.util.List::isEmpty));
    }

    @Test
    void shouldNotifyOrganizerWhenSelfDeleteFreesFutureSeats() {
        var event = new pl.fireacademy.domain.event.Event(
                pl.fireacademy.domain.event.EventCategory.CAMP, "Obóz letni", java.time.LocalDate.now().plusDays(7));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("Password123", "encoded-password")).thenReturn(true);
        when(enrollmentErasureService.eraseForUser(userId)).thenReturn(erasure(1, 0, java.util.List.of(event)));

        service.deleteMe(userId, new DeleteAccountRequest("Password123"));

        verify(enrollmentMailService).sendAccountSelfDeletedNotification(
                eq(user.getFullName()), eq(user.getEmail()),
                argThat(lines -> lines.size() == 1 && lines.getFirst().startsWith("Obóz letni")));
    }

    @Test
    void shouldThrowWhenDeletePasswordInvalid() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrong", "encoded-password")).thenReturn(false);
        when(passwordAttempts.recordFailure(userId)).thenReturn(user);
        when(msg.get("user.password.invalid")).thenReturn("Nieprawidłowe hasło");

        assertThrows(IllegalArgumentException.class,
            () -> service.deleteMe(userId, new DeleteAccountRequest("wrong")));
    }

    @Test
    void shouldThrowWhenDeleteWithNullPasswordForPasswordUser() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordAttempts.recordFailure(userId)).thenReturn(user);
        when(msg.get("user.password.invalid")).thenReturn("Nieprawidłowe hasło");

        assertThrows(IllegalArgumentException.class,
            () -> service.deleteMe(userId, new DeleteAccountRequest(null)));
    }

    // A stolen access token used to be an unlimited password oracle: change-password and delete-account
    // compared the current password with no count kept. They now share the login lockout.

    @Test
    void shouldCountAWrongCurrentPasswordTowardsTheLockout() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrong", "encoded-password")).thenReturn(false);
        when(passwordAttempts.recordFailure(userId)).thenReturn(user);
        when(msg.get("user.password.invalid")).thenReturn("Nieprawidłowe hasło");

        assertThrows(IllegalArgumentException.class,
            () -> service.changePassword(userId, new ChangePasswordRequest("wrong", "new12345")));
        verify(passwordAttempts).recordFailure(userId);
    }

    @Test
    void shouldCountAWrongPasswordOnAccountDeletionToo() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrong", "encoded-password")).thenReturn(false);
        when(passwordAttempts.recordFailure(userId)).thenReturn(user);
        when(msg.get("user.password.invalid")).thenReturn("Nieprawidłowe hasło");

        assertThrows(IllegalArgumentException.class,
            () -> service.deleteMe(userId, new DeleteAccountRequest("wrong")));
        verify(passwordAttempts).recordFailure(userId);
        verify(userRepository, never()).deleteById(any());
    }

    @Test
    void shouldReportTheLockWhenTheFailureJustCountedLocksTheAccount() {
        User counted = new User("jan@test.com", "Jan", "Kowalski", "123456789");
        for (int i = 0; i < 5; i++) counted.incrementFailedLoginAttempts();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrong", "encoded-password")).thenReturn(false);
        when(passwordAttempts.recordFailure(userId)).thenReturn(counted);
        when(msg.get(eq("auth.login.locked"), any())).thenReturn("Konto zablokowane");

        assertThrows(IllegalStateException.class,
            () -> service.changePassword(userId, new ChangePasswordRequest("wrong", "new12345")));
    }

    @Test
    void shouldRefuseThePasswordChangeWhileTheAccountIsLockedWithoutCheckingThePassword() {
        for (int i = 0; i < 5; i++) user.incrementFailedLoginAttempts();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(msg.get(eq("auth.login.locked"), any())).thenReturn("Konto zablokowane");

        assertThrows(IllegalStateException.class,
            () -> service.changePassword(userId, new ChangePasswordRequest("encoded-password", "new12345")));
        verify(passwordEncoder, never()).matches(any(), any());
        verify(passwordAttempts, never()).recordFailure(any());
    }

    @Test
    void shouldPurgeAbandonedUnconsentedAccounts() throws Exception {
        User abandoned = new User("ghost@test.com", "Ghost", "User", null);
        UUID abandonedId = UUID.randomUUID();
        setId(abandoned, abandonedId);
        abandoned.setOauthProvider("google");
        when(userRepository.findByOauthProviderIsNotNullAndPrivacyAcceptedAtIsNullAndCreatedAtBefore(any()))
                .thenReturn(java.util.List.of(abandoned));
        when(enrollmentErasureService.eraseForUser(abandonedId)).thenReturn(erasure(0, 0, java.util.List.of()));

        int deleted = service.purgeAbandonedUnconsentedAccounts(7);

        assertEquals(1, deleted);
        verify(userRepository).deleteById(abandonedId);
        verify(authTokenRepository).deleteAllByUserId(abandonedId);
        verify(jwtAuthenticationFilter).evictUser(abandonedId);
        // An abandoned account has no enrollments → no mail to the organizer.
        verifyNoInteractions(enrollmentMailService);
    }

    @Test
    void shouldDoNothingWhenNoAbandonedAccounts() {
        when(userRepository.findByOauthProviderIsNotNullAndPrivacyAcceptedAtIsNullAndCreatedAtBefore(any()))
                .thenReturn(java.util.List.of());

        int deleted = service.purgeAbandonedUnconsentedAccounts(7);

        assertEquals(0, deleted);
        verify(userRepository, never()).deleteById(any());
    }

    @Test
    void shouldGrantMarketingConsentWhenEnabled() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(user)).thenReturn(user);

        UserResponse result = service.updateMarketing(userId, new UpdateMarketingRequest(true));

        assertTrue(user.hasMarketingConsent());
        assertTrue(result.marketingConsent());
        verify(jwtAuthenticationFilter).evictUser(userId);
    }

    @Test
    void shouldRevokeMarketingConsentWhenDisabled() {
        user.setMarketingConsentAt(java.time.Instant.now());
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(user)).thenReturn(user);

        UserResponse result = service.updateMarketing(userId, new UpdateMarketingRequest(false));

        assertFalse(user.hasMarketingConsent());
        assertFalse(result.marketingConsent());
    }

    @Test
    void shouldSetPrivacyAndMarketingOnConsentsForGoogleUser() {
        user.setPrivacyAcceptedAt(null);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(user)).thenReturn(user);

        UserResponse result = service.submitConsents(userId, new ConsentsRequest(true, true));

        assertTrue(user.hasPrivacyAccepted());
        assertTrue(user.hasMarketingConsent());
        assertTrue(result.privacyAccepted());
        assertTrue(result.marketingConsent());
    }

    @Test
    void shouldRejectConsentsWhenPrivacyMissingAndNotAccepted() {
        user.setPrivacyAcceptedAt(null);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(msg.get("validation.privacy.required")).thenReturn("Wymagana polityka");

        assertThrows(IllegalArgumentException.class,
            () -> service.submitConsents(userId, new ConsentsRequest(false, true)));
        verify(userRepository, never()).save(any());
    }

    @Test
    void shouldReturnAdminFlagForAdminUser() {
        user.setRole(UserRole.ADMIN);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        UserResponse result = service.getMe(userId);

        assertTrue(result.isAdmin());
        assertEquals("ADMIN", result.role());
    }

    private static void setId(User user, UUID id) throws Exception {
        Field idField = User.class.getDeclaredField("id");
        idField.setAccessible(true);
        idField.set(user, id);
    }
}
