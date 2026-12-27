package pl.fireacademy.api.auth;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.config.SecurityConfig;
import pl.fireacademy.domain.auth.AuthToken;
import pl.fireacademy.domain.auth.AuthTokenRepository;
import pl.fireacademy.domain.auth.TokenType;
import pl.fireacademy.domain.user.User;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Two changes to one account at the same moment, against a real database: the older state must never win. */
class ConcurrentAccountChangeIntegrationTest extends BaseIntegrationTest {

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(SecurityConfig.BCRYPT_STRENGTH);

    @Autowired private AuthTokenRepository authTokenRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;

    private User account(String email) {
        User user = new User(email, "Jan", "Kowalski", "500600700");
        user.setPasswordHash(ENCODER.encode("OldPassword123"));
        user.markEmailVerified();
        return userRepository.save(user);
    }

    private int login(String email, String password) throws Exception {
        return mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
            .andReturn().getResponse().getStatus();
    }

    private String resetLinkFor(User user) {
        String raw = jwtService.generateSecureToken();
        authTokenRepository.save(new AuthToken(user, jwtService.hashToken(raw), TokenType.PASSWORD_RESET,
            Instant.now().plusSeconds(3600)));
        return raw;
    }

    private int resetWith(String rawToken, String newPassword) throws Exception {
        return mockMvc.perform(post("/api/auth/reset-password")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"" + rawToken + "\",\"newPassword\":\"" + newPassword + "\"}"))
            .andReturn().getResponse().getStatus();
    }

    @Test
    void shouldRefuseALoginWithTheOldPasswordThatOverlapsAReset() throws Exception {
        User user = account("overlap-it@test.com");
        String newHash = ENCODER.encode("NewPassword123");
        TransactionTemplate reset = new TransactionTemplate(transactionManager);

        try (var executor = Executors.newSingleThreadExecutor()) {
            // The new password is written but not committed yet when the login reads the account
            Future<Integer> status = reset.execute(tx -> {
                jdbcTemplate.update("UPDATE users SET password_hash = ? WHERE id = ?", newHash, user.getId());
                Future<Integer> running = executor.submit(() -> login("overlap-it@test.com", "OldPassword123"));
                waitUntilFinishedOrBlocked(running);
                return running;
            });
            assertEquals(400, status.get());
        }

        assertEquals(newHash, userRepository.findById(user.getId()).orElseThrow().getPasswordHash());
        assertEquals(0, tokensOf(user.getId(), TokenType.REFRESH_TOKEN), "the old password must not leave a session behind");
    }

    /** The reset had already accepted its link when the owner changed the password, which revokes that link. */
    @Test
    void shouldRefuseAResetWhoseLinkIsRevokedWhileItRuns() throws Exception {
        User user = account("revoked-it@test.com");
        String link = resetLinkFor(user);
        String newHash = ENCODER.encode("NewPassword123");
        TransactionTemplate change = new TransactionTemplate(transactionManager);

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<Integer> status = change.execute(tx -> {
                jdbcTemplate.update("UPDATE users SET password_hash = ? WHERE id = ?", newHash, user.getId());
                jdbcTemplate.update("DELETE FROM auth_tokens WHERE user_id = ?", user.getId());
                Future<Integer> running = executor.submit(() -> resetWith(link, "OtherPassword123"));
                waitUntilFinishedOrBlocked(running);
                return running;
            });
            assertEquals(400, status.get());
        }

        assertEquals(newHash, userRepository.findById(user.getId()).orElseThrow().getPasswordHash());
    }

    /** Bounded, so a request that never waits for the row fails the assertions instead of hanging the test. */
    private void waitUntilFinishedOrBlocked(Future<?> running) {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (!running.isDone() && System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.onSpinWait();
        }
    }

    private int tokensOf(UUID userId, TokenType type) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM auth_tokens WHERE user_id = ? AND token_type = ?",
            Integer.class, userId, type.name());
    }

    @Test
    void shouldKeepTheNewPasswordWhenAnAdminEditsTheAccountAtTheSameTime() {
        User user = account("edited-it@test.com");
        jdbcTemplate.update("UPDATE users SET updated_at = '2020-01-01' WHERE id = ?", user.getId());
        TransactionTemplate adminEdit = new TransactionTemplate(transactionManager);
        TransactionTemplate reset = new TransactionTemplate(transactionManager);
        reset.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        adminEdit.executeWithoutResult(tx -> {
            User read = userRepository.findById(user.getId()).orElseThrow();
            reset.executeWithoutResult(inner ->
                jdbcTemplate.update("UPDATE users SET password_hash = 'new-hash' WHERE id = ?", user.getId()));
            read.setAthlete(true);
            userRepository.save(read);
        });

        User stored = userRepository.findById(user.getId()).orElseThrow();
        assertTrue(stored.isAthlete());
        assertEquals("new-hash", stored.getPasswordHash());
        assertEquals(1, jdbcTemplate.queryForObject(
            "SELECT count(*) FROM users WHERE id = ? AND updated_at > '2021-01-01'", Integer.class, user.getId()),
            "a partial update must still carry the modification time");
    }

    @Test
    void shouldCountEveryWrongPasswordSentInParallel() throws Exception {
        User user = account("parallel-it@test.com");
        try (var executor = Executors.newFixedThreadPool(4)) {
            var attempts = java.util.stream.IntStream.range(0, 4)
                .mapToObj(i -> executor.submit(() -> login("parallel-it@test.com", "WrongPassword" + i))).toList();
            for (var attempt : attempts) {
                assertEquals(400, attempt.get());
            }
        }
        assertEquals(4, userRepository.findById(user.getId()).orElseThrow().getFailedLoginAttempts());
    }

    @Test
    void shouldKillEveryResetLinkOnceOneOfThemIsUsed() throws Exception {
        User user = account("reset-it@test.com");
        String older = resetLinkFor(user);
        String newer = resetLinkFor(user);

        assertEquals(200, resetWith(newer, "FreshPassword123"));

        assertEquals(400, resetWith(older, "OtherPassword123"));
        assertEquals(400, resetWith(newer, "OtherPassword123"));
        assertEquals(200, login("reset-it@test.com", "FreshPassword123"));
    }

    @Test
    void shouldKillAResetLinkWhenThePasswordIsChangedInTheSettings() throws Exception {
        User user = account("change-it@test.com");
        String link = resetLinkFor(user);

        mockMvc.perform(put("/api/user/me/password")
                .header("Authorization", "Bearer " + jwtService.generateAccessToken(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"currentPassword\":\"OldPassword123\",\"newPassword\":\"FreshPassword123\"}"))
            .andExpect(status().is2xxSuccessful());

        assertEquals(400, resetWith(link, "OtherPassword123"));
        assertEquals(200, login("change-it@test.com", "FreshPassword123"));
    }
}
