package pl.fireacademy.api.auth;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.config.SecurityConfig;
import pl.fireacademy.domain.auth.AuthToken;
import pl.fireacademy.domain.auth.AuthTokenRepository;
import pl.fireacademy.domain.auth.TokenType;
import pl.fireacademy.domain.user.User;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthControllerIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private AuthTokenRepository authTokenRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void shouldRegisterNewUser() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                        "email": "newuser-register@test.com",
                        "password": "StrongPass123",
                        "firstName": "Jan",
                        "lastName": "Kowalski",
                        "acceptedPrivacy": true
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.message").exists());

        assertTrue(userRepository.existsByEmail("newuser-register@test.com"));
    }

    @Test
    void shouldRejectDuplicateEmail() throws Exception {
        mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"email":"dup@test.com","password":"StrongPass123","firstName":"Jan","lastName":"Kowalski","acceptedPrivacy":true}
                """))
            .andExpect(status().isOk());

        mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"email":"dup@test.com","password":"StrongPass123","firstName":"Anna","lastName":"Nowak","acceptedPrivacy":true}
                """))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void shouldRejectInvalidRegistration() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"invalid","password":"short","firstName":"","lastName":"","acceptedPrivacy":true}
                    """))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void shouldLoginWithVerifiedUser() throws Exception {
        User user = new User("logintest@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash(new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(12)
            .encode("TestPassword123"));
        user.markEmailVerified();
        userRepository.save(user);

        mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"logintest@test.com","password":"TestPassword123"}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.accessToken").isNotEmpty())
            .andExpect(jsonPath("$.refreshToken").isNotEmpty())
            .andExpect(jsonPath("$.expiresIn").value(900));
    }

    @Test
    void shouldRejectLoginWithWrongPassword() throws Exception {
        User user = new User("wrongpw@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash(new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(12)
            .encode("CorrectPassword123"));
        user.markEmailVerified();
        userRepository.save(user);

        mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"wrongpw@test.com","password":"WrongPassword123"}
                    """))
            .andExpect(status().isBadRequest());
    }

    @Test
    void shouldUpgradeALowerCostHashOnSuccessfulLogin() throws Exception {
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(SecurityConfig.BCRYPT_STRENGTH);
        User user = new User("oldcost@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash(new BCryptPasswordEncoder(10).encode("TestPassword123"));
        user.markEmailVerified();
        userRepository.save(user);

        mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"oldcost@test.com","password":"TestPassword123"}
                    """))
            .andExpect(status().isOk());

        String stored = userRepository.findByEmailIgnoreCase("oldcost@test.com").orElseThrow().getPasswordHash();
        assertFalse(encoder.upgradeEncoding(stored));
        assertTrue(encoder.matches("TestPassword123", stored));
    }

    @Test
    void shouldKeepALowerCostHashWhenThePasswordIsWrong() throws Exception {
        String oldHash = new BCryptPasswordEncoder(10).encode("TestPassword123");
        User user = new User("oldcostwrong@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash(oldHash);
        user.markEmailVerified();
        userRepository.save(user);

        mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"oldcostwrong@test.com","password":"WrongPassword123"}
                    """))
            .andExpect(status().isBadRequest());

        assertEquals(oldHash,
            userRepository.findByEmailIgnoreCase("oldcostwrong@test.com").orElseThrow().getPasswordHash());
    }

    @Test
    void shouldRejectLoginWithUnverifiedEmail() throws Exception {
        User user = new User("unverified@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash(new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(12)
            .encode("Password123"));
        userRepository.save(user);

        mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"unverified@test.com","password":"Password123"}
                    """))
            .andExpect(status().isConflict());
    }

    @Test
    void shouldVerifyEmail() throws Exception {
        User user = new User("verify@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash("hash");
        userRepository.save(user);

        String rawToken = jwtService.generateSecureToken();
        String tokenHash = jwtService.hashToken(rawToken);
        AuthToken authToken = new AuthToken(user, tokenHash, TokenType.EMAIL_VERIFICATION,
            Instant.now().plusSeconds(900));
        authTokenRepository.save(authToken);

        mockMvc.perform(post("/api/auth/verify-email")
                .param("token", rawToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.message").exists());

        User verified = userRepository.findByEmail("verify@test.com").orElseThrow();
        assertTrue(verified.isEmailVerified());
    }

    @Test
    void shouldRejectInvalidVerificationToken() throws Exception {
        mockMvc.perform(post("/api/auth/verify-email")
                .param("token", "invalid-token"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void shouldRefreshTokens() throws Exception {
        User user = new User("refresh@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash("hash");
        user.markEmailVerified();
        userRepository.save(user);

        String refreshToken = jwtService.generateRefreshToken(user);
        String refreshHash = jwtService.hashToken(refreshToken);
        AuthToken storedToken = new AuthToken(user, refreshHash, TokenType.REFRESH_TOKEN,
            Instant.now().plusMillis(jwtService.getRefreshTokenExpirationMs()));
        authTokenRepository.save(storedToken);

        mockMvc.perform(post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refreshToken + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.accessToken").isNotEmpty())
            .andExpect(jsonPath("$.refreshToken").isNotEmpty());
    }

    /**
     * The status matters as much as the rejection. The frontend ends a session on 401/403 and on
     * nothing else — deliberately, so that a 429 from the rate limiter or a 502 mid-deploy cannot log
     * out a valid account. A refused refresh token answered with 400 would land in that same
     * "transient" bucket, and the app would keep insisting the user was logged in while every request
     * failed, with no way back but clearing storage by hand.
     */
    @Test
    void shouldAnswerUnauthorizedWhenTheRefreshTokenWasRevoked() throws Exception {
        User user = new User("revoked@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash("hash");
        user.markEmailVerified();
        userRepository.save(user);

        // A well-formed token that was never stored — the shape of one that was logged out or rotated
        // past its grace window.
        String refreshToken = jwtService.generateRefreshToken(user);

        mockMvc.perform(post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refreshToken + "\"}"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));
    }

    @Test
    void shouldAnswerUnauthorizedWhenTheRefreshTokenIsNotEvenAToken() throws Exception {
        mockMvc.perform(post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"not-a-jwt\"}"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));
    }

    @Test
    void shouldLogout() throws Exception {
        User user = new User("logout@test.com", "Jan", "Kowalski", null);
        user.setPasswordHash("hash");
        user.markEmailVerified();
        userRepository.save(user);

        String refreshToken = jwtService.generateRefreshToken(user);
        String refreshHash = jwtService.hashToken(refreshToken);
        AuthToken storedToken = new AuthToken(user, refreshHash, TokenType.REFRESH_TOKEN,
            Instant.now().plusMillis(jwtService.getRefreshTokenExpirationMs()));
        authTokenRepository.save(storedToken);

        mockMvc.perform(post("/api/auth/logout")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refreshToken + "\"}"))
            .andExpect(status().isNoContent());
    }

    /**
     * Logging out deletes the row. Marking it used left it refreshable for the 30-second rotation
     * grace window, so the session outlived the click on "log out" — and, with reuse detection, a
     * stale tab refreshing after it would have ended every other session of that person.
     */
    @Test
    void shouldRefuseARefreshTokenRightAfterLogout() throws Exception {
        User user = verifiedUser("logout-grace@test.com");
        String refreshToken = storedRefreshToken(user);
        String otherSession = storedRefreshToken(user);

        mockMvc.perform(post("/api/auth/logout")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refreshToken + "\"}"))
            .andExpect(status().isNoContent());

        refresh(refreshToken).andExpect(status().isUnauthorized());
        // Logging out one device is not a theft: the other device keeps its session.
        refresh(otherSession).andExpect(status().isOk());
    }

    /**
     * A rotated token presented again after the grace window is either a stolen copy or the owner
     * coming back after the thief rotated it — every session of that person ends.
     */
    @Test
    void shouldRevokeEverySessionWhenARotatedRefreshTokenIsReplayed() throws Exception {
        User user = verifiedUser("reuse@test.com");
        String rotated = storedRefreshToken(user);
        String otherSession = storedRefreshToken(user);
        refresh(rotated).andExpect(status().isOk());
        jdbcTemplate.update("UPDATE auth_tokens SET used_at = now() - interval '1 minute' WHERE token_hash = ?",
            jwtService.hashToken(rotated));

        refresh(rotated)
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));

        refresh(otherSession).andExpect(status().isUnauthorized());
        // Including the pair the first rotation issued: nothing of this person's survives.
        assertEquals(0, jdbcTemplate.queryForObject(
            "SELECT count(*) FROM auth_tokens WHERE user_id = ? AND token_type = 'REFRESH_TOKEN'",
            Integer.class, user.getId()));
    }

    /**
     * Two tabs share one refresh token and race to rotate it; the loser comes in seconds later with
     * the rotated one. Inside the grace window that is not reuse and must end nothing.
     */
    @Test
    void shouldNotTreatAReplayInsideTheGraceWindowAsReuse() throws Exception {
        User user = verifiedUser("grace-tabs@test.com");
        String shared = storedRefreshToken(user);
        String otherSession = storedRefreshToken(user);
        refresh(shared).andExpect(status().isOk());

        refresh(shared).andExpect(status().isOk());

        refresh(otherSession).andExpect(status().isOk());
    }

    @Test
    void shouldKeepOtherSessionsWhenTheRefreshTokenIsMerelyUnknown() throws Exception {
        User user = verifiedUser("unknown-token@test.com");
        String otherSession = storedRefreshToken(user);

        refresh(jwtService.generateRefreshToken(user)).andExpect(status().isUnauthorized());

        refresh(otherSession).andExpect(status().isOk());
    }

    private User verifiedUser(String email) {
        User user = new User(email, "Jan", "Kowalski", null);
        user.setPasswordHash("hash");
        user.markEmailVerified();
        return userRepository.save(user);
    }

    private String storedRefreshToken(User user) {
        String refreshToken = jwtService.generateRefreshToken(user);
        authTokenRepository.save(new AuthToken(user, jwtService.hashToken(refreshToken), TokenType.REFRESH_TOKEN,
            Instant.now().plusMillis(jwtService.getRefreshTokenExpirationMs())));
        return refreshToken;
    }

    private ResultActions refresh(String refreshToken) throws Exception {
        return mockMvc.perform(post("/api/auth/refresh")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"refreshToken\":\"" + refreshToken + "\"}"));
    }

    @Test
    void shouldAutoPromoteAdminEmailOnRegister() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                        "email": "admin@fireacademy.test",
                        "password": "StrongPass123",
                        "firstName": "Admin",
                        "lastName": "Fire",
                        "acceptedPrivacy": true
                    }
                    """))
            .andExpect(status().isOk());

        User admin = userRepository.findByEmail("admin@fireacademy.test").orElseThrow();
        assertEquals(pl.fireacademy.domain.user.UserRole.ADMIN, admin.getRole());
    }

    @Test
    void shouldHandleForgotPasswordForNonExistentEmail() throws Exception {
        mockMvc.perform(post("/api/auth/forgot-password")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"nonexistent@test.com\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.message").exists());
    }
}
