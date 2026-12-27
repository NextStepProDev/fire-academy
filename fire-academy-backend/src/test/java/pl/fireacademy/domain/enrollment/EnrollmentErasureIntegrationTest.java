package pl.fireacademy.domain.enrollment;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.api.admin.AdminUserService;
import pl.fireacademy.api.user.UserEnrollmentDtos.EnrollRequest;
import pl.fireacademy.api.user.UserEnrollmentService;
import pl.fireacademy.domain.event.Event;
import pl.fireacademy.domain.event.EventCategory;
import pl.fireacademy.domain.event.EventRepository;
import pl.fireacademy.infrastructure.mail.EnrollmentMailService;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** No enrollment may keep personal data once there is no account it belongs to. */
class EnrollmentErasureIntegrationTest extends BaseIntegrationTest {

    @Autowired private EnrollmentRepository enrollmentRepository;
    @Autowired private EventRepository eventRepository;
    @Autowired private UserEnrollmentService userEnrollmentService;
    @Autowired private AdminUserService adminUserService;
    @Autowired private TransactionTemplate transaction;
    @Autowired private JdbcTemplate jdbc;

    @MockitoBean private EnrollmentMailService enrollmentMailService;

    private Event event(LocalDate date) {
        return eventRepository.save(new Event(EventCategory.CAMP, "Obóz", date));
    }

    @Test
    void shouldNotLeavePersonalDataBehindWhenASignUpIsInProgressDuringTheDeletion() throws Exception {
        adminToken();
        userToken();
        UUID admin = adminUserId();
        UUID user = regularUserId();
        UUID eventId = event(LocalDate.now().plusDays(10)).getId();
        var signedUp = new CountDownLatch(1);
        var commit = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(2)) {
            var signUp = pool.submit(() -> transaction.execute(status -> {
                userEnrollmentService.enroll(user, new EnrollRequest(eventId, null));
                enrollmentRepository.flush();
                signedUp.countDown();
                try {
                    return commit.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
            assertTrue(signedUp.await(20, TimeUnit.SECONDS));

            var deletion = pool.submit(() -> adminUserService.delete(admin, user, false));
            assertThrows(TimeoutException.class, () -> deletion.get(2, TimeUnit.SECONDS), "it has to wait for the sign-up");
            commit.countDown();
            signUp.get(20, TimeUnit.SECONDS);
            deletion.get(20, TimeUnit.SECONDS);
        }

        assertTrue(userRepository.findById(user).isEmpty());
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM enrollments WHERE user_id IS NULL AND email NOT LIKE '%@usuniety.rodo'", Integer.class));
    }

    /** V45, run again here because on an empty test database it had nothing to do. */
    @Test
    void shouldAnonymizeOnlyFinishedSignUpsFromBeforeAccounts() throws Exception {
        UUID old = signUpWithoutAccount(LocalDate.now().minusDays(100), "2026-06-01");
        UUID stillAhead = signUpWithoutAccount(LocalDate.now().plusDays(10), "2026-06-01");
        UUID later = signUpWithoutAccount(LocalDate.now().minusDays(1), "2026-07-01");
        userToken();
        UUID withAccount = signUpWithoutAccount(LocalDate.now().minusDays(100), "2026-06-01");
        jdbc.update("UPDATE enrollments SET user_id = ? WHERE id = ?", regularUserId(), withAccount);

        jdbc.execute(new ClassPathResource("db/migration/V45__anonymize_pre_account_enrollments.sql")
                .getContentAsString(StandardCharsets.UTF_8));

        Enrollment erased = enrollmentRepository.findById(old).orElseThrow();
        assertTrue(erased.isAnonymized());
        assertEquals("anonimowy-" + old + "@usuniety.rodo", erased.getEmail());
        assertEquals("Dane usunięte", erased.getFirstName() + " " + erased.getLastName());
        assertNull(erased.getPhone());
        assertNull(erased.getNote());
        for (UUID kept : new UUID[]{stillAhead, later, withAccount}) {
            assertEquals("jan@test.com", enrollmentRepository.findById(kept).orElseThrow().getEmail());
        }
    }

    private UUID signUpWithoutAccount(LocalDate eventDate, String createdOn) {
        UUID id = enrollmentRepository.save(new Enrollment(event(eventDate), "Jan", "Kowalski", "jan@test.com",
                "500600700", "notatka", false)).getId();
        jdbc.update("UPDATE enrollments SET created_at = ?::date WHERE id = ?", createdOn, id);
        return id;
    }
}
