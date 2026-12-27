package pl.fireacademy.api.user;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.domain.user.User;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Wrong passwords given at password change and account deletion, counted in the real database. */
class PasswordAttemptsIntegrationTest extends BaseIntegrationTest {

    @Autowired private PasswordAttempts attempts;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void shouldCountBothWrongPasswordsSentAtTheSameMoment() throws Exception {
        var id = userRepository.save(new User("jan@fireacademy.test", "Jan", "Kowalski", "123456789")).getId();

        try (var pool = Executors.newFixedThreadPool(2)) {
            var started = new CountDownLatch(2);
            // Both start while the row is held, so they are certain to overlap.
            var futures = new TransactionTemplate(transactionManager).execute(status -> {
                userRepository.findByIdForUpdate(id);
                var both = Stream.of(1, 2)
                        .map(n -> pool.submit(() -> { started.countDown(); return attempts.recordFailure(id); })).toList();
                try {
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return both;
            });
            for (var f : Objects.requireNonNull(futures)) {
                f.get(15, TimeUnit.SECONDS);
            }
        }

        assertEquals(2, userRepository.findById(id).orElseThrow().getFailedLoginAttempts());
    }

    @Test
    void shouldNotExtendALockThatIsAlreadyOn() {
        var id = userRepository.save(new User("jan@fireacademy.test", "Jan", "Kowalski", "123456789")).getId();
        for (int i = 0; i < 5; i++) {
            attempts.recordFailure(id);
        }
        var lockedUntil = userRepository.findById(id).orElseThrow().getLockedUntil();
        assertNotNull(lockedUntil);

        assertTrue(attempts.recordFailure(id).isAccountLocked());

        assertEquals(lockedUntil, userRepository.findById(id).orElseThrow().getLockedUntil());
    }
}
