package pl.fireacademy.api.user;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.api.auth.AuthService;
import pl.fireacademy.domain.auth.AuthTokenRepository;
import pl.fireacademy.domain.auth.TokenType;
import pl.fireacademy.domain.enrollment.Enrollment;
import pl.fireacademy.domain.enrollment.EnrollmentRepository;
import pl.fireacademy.domain.event.Event;
import pl.fireacademy.domain.event.EventCategory;
import pl.fireacademy.domain.event.EventRepository;
import pl.fireacademy.domain.training.PersonalTraining;
import pl.fireacademy.domain.training.PersonalTrainingRepository;
import pl.fireacademy.domain.training.TrainingKind;
import pl.fireacademy.domain.user.User;
import pl.fireacademy.domain.user.UserRole;
import pl.fireacademy.infrastructure.mail.AuthMailService;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Accounts that registered and never confirmed their address. The clock is moved instead of the rows:
 * {@code users.created_at} is not updatable, so a back-dated account could only be built around JPA.
 */
class UnverifiedAccountRetentionIntegrationTest extends BaseIntegrationTest {

    private static final int RETENTION_DAYS = 7;

    @Autowired private UserService userService;
    @Autowired private AuthService authService;
    @Autowired private AuthTokenRepository authTokenRepository;
    @Autowired private EventRepository eventRepository;
    @Autowired private EnrollmentRepository enrollmentRepository;
    @Autowired private PersonalTrainingRepository personalTrainingRepository;
    @MockitoBean private AuthMailService authMailService;

    private Instant registeredAt;

    @BeforeEach
    void setUp() {
        registeredAt = Instant.now();
    }

    private User unverified(String email) {
        return userRepository.save(new User(email, "Jan", "Kowalski", "123456789"));
    }

    private Instant after(Duration elapsed) {
        return registeredAt.plus(elapsed);
    }

    private int purgeAfterDays(int days) {
        return userService.purgeUnverifiedAccounts(after(Duration.ofDays(days)), RETENTION_DAYS);
    }

    @Test
    void shouldDeleteUnverifiedAccountOnlyAfterRetentionPeriod() {
        User user = unverified("stale@test.com");

        assertEquals(0, purgeAfterDays(6));
        assertTrue(userRepository.existsById(user.getId()));

        assertEquals(1, purgeAfterDays(8));
        assertFalse(userRepository.existsById(user.getId()));
    }

    @Test
    void shouldKeepVerifiedAndAdminAccounts() {
        User verified = unverified("verified@test.com");
        verified.markEmailVerified();
        userRepository.save(verified);
        User admin = unverified("admin@test.com");
        admin.setRole(UserRole.ADMIN);
        userRepository.save(admin);

        assertEquals(0, purgeAfterDays(365));
    }

    @Test
    void shouldKeepAndNotRemindAccountsSomebodyReliesOn() {
        User enrolled = unverified("enrolled@test.com");
        Event event = eventRepository.save(new Event(EventCategory.CAMP, "Obóz", LocalDate.now().plusDays(30)));
        enrollmentRepository.save(Enrollment.forUser(event, enrolled, null, true));
        User athlete = unverified("athlete@test.com");
        athlete.setAthlete(true);
        userRepository.save(athlete);
        // The flag has been cleared, but the hidden plan is still there.
        User formerAthlete = unverified("former@test.com");
        personalTrainingRepository.save(
                new PersonalTraining(formerAthlete, TrainingKind.TRAINING, LocalDate.now(), "Siła", true));

        assertEquals(0, authService.sendVerificationReminders(
                after(Duration.ofDays(6).plusHours(1)), RETENTION_DAYS));
        assertEquals(0, purgeAfterDays(30));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldRemindOnceOnTheLastDayWithLinkThatOutlivesTheNight() {
        User user = unverified("lastday@test.com");
        Instant lastDay = after(Duration.ofDays(6).plusHours(1));

        assertEquals(0, authService.sendVerificationReminders(lastDay.minus(Duration.ofDays(1)), RETENTION_DAYS));
        verify(authMailService, never()).sendVerificationReminders(anyList());
        assertEquals(1, authService.sendVerificationReminders(lastDay, RETENTION_DAYS));
        assertEquals(0, userService.purgeUnverifiedAccounts(lastDay, RETENTION_DAYS));
        assertEquals(0, authService.sendVerificationReminders(lastDay.plus(Duration.ofDays(1)), RETENTION_DAYS));

        ArgumentCaptor<List<AuthMailService.VerificationReminder>> captor = ArgumentCaptor.forClass(List.class);
        verify(authMailService).sendVerificationReminders(captor.capture());
        var reminder = captor.getValue().getFirst();
        assertEquals("lastday@test.com", reminder.email());
        assertTrue(authTokenRepository.findValidToken(jwtService.hashToken(reminder.token()),
                TokenType.EMAIL_VERIFICATION, Instant.now().plus(Duration.ofHours(23))).isPresent());

        // The link really confirms the account, and a confirmed account stays.
        authService.verifyEmail(reminder.token());
        assertEquals(0, purgeAfterDays(8));
        assertTrue(userRepository.existsById(user.getId()));
    }
}
