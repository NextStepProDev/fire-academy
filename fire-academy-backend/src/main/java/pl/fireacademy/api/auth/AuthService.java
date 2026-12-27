package pl.fireacademy.api.auth;

import pl.fireacademy.infrastructure.mail.MailDispatcher;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import pl.fireacademy.api.InvalidRefreshTokenException;
import pl.fireacademy.api.auth.AuthDtos.*;
import pl.fireacademy.domain.auth.AuthToken;
import pl.fireacademy.domain.auth.AuthTokenRepository;
import pl.fireacademy.domain.auth.TokenType;
import pl.fireacademy.config.AdminEmailConfig;
import pl.fireacademy.domain.user.User;
import pl.fireacademy.domain.user.UserRepository;
import pl.fireacademy.domain.user.UserRole;
import pl.fireacademy.infrastructure.i18n.MessageService;
import pl.fireacademy.infrastructure.mail.AuthMailService;
import pl.fireacademy.infrastructure.security.JwtService;
import pl.fireacademy.infrastructure.security.PasswordPolicyValidator;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final Set<String> SUPPORTED_LANGUAGES = Set.of("pl");
    // A format-valid BCrypt hash used solely for a dummy comparison when the account does not
    // exist — it evens out the response time and blocks user enumeration. Its cost must equal
    // SecurityConfig.BCRYPT_STRENGTH: at a lower cost an unknown address answers measurably faster
    // than a real one, which gives the enumeration back (AuthServiceTest pins this).
    static final String DUMMY_PASSWORD_HASH = "$2a$12$MA7ZGBD/8kjdUrZ/zk1d2e5IcsjUA83W0FCOK65UMf2Znb7EJk422";
    private static final Duration EMAIL_VERIFICATION_EXPIRATION = Duration.ofMinutes(15);
    // The reminder goes out at night and is read during the day, so a 15-minute link would be dead on
    // arrival. A day matches what the mail promises: the account goes on the next nightly run.
    private static final Duration REMINDER_LINK_EXPIRATION = Duration.ofHours(24);
    private static final Duration PASSWORD_RESET_EXPIRATION = Duration.ofHours(1);
    private static final Duration RESEND_COOLDOWN = Duration.ofMinutes(1);
    // Ceiling on unsolicited mail to a single address, on top of the one-minute cooldown above and the
    // per-IP limit on /api/auth/. Neither of those caps what matters here: both "forgot password" and
    // "resend verification" mail a stranger on request, so anyone can point them at a victim's inbox and,
    // rotating IPs, keep it up for an hour a message. That also burns the Gmail relay's daily allowance
    // (500), and once it is gone nobody gets a verification or reset mail until the counter rolls over.
    // Three an hour is more than a person who lost a message to a spam folder will ever need.
    private static final Duration MAIL_QUOTA_WINDOW = Duration.ofHours(1);
    private static final int MAIL_QUOTA_PER_ADDRESS = 3;
    // ...and six a day, because three an hour still adds up to 72: seven known addresses would have spent the
    // whole relay allowance without a single account of the sender's own.
    static final int MAIL_QUOTA_PER_ADDRESS_DAILY = 6;
    // Mail to addresses nobody has confirmed: registration, and both flows above while the account is still
    // unverified. The per-address quota cannot bound it, because whoever registers picks a new address every
    // time. The nightly reminders count too. Together with BrandedMailSender.NOTICES_PER_DAY (200) this leaves
    // about 150 of the relay's 500 for people who already have a confirmed account. Far above what the club
    // sees in a day.
    static final int UNVERIFIED_MAIL_PER_DAY = 150;
    // Grace window after refresh-token rotation: a just-used token stays acceptable this long,
    // so concurrent tabs racing to refresh don't get logged out (they share one refresh token).
    private static final Duration REFRESH_ROTATION_GRACE = Duration.ofSeconds(30);

    private final UserRepository userRepository;
    private final AuthTokenRepository authTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AuthMailService authMailService;
    private final AdminEmailConfig adminEmailConfig;
    private final MessageService msg;
    private final PasswordPolicyValidator passwordPolicy;
    private final TransactionTemplate transaction;

    // One counter per recipient, both flows sharing it: the thing being rationed is somebody else's
    // inbox, not either endpoint. In memory on purpose — a restart resetting it costs nothing, and a
    // DB row per attempt would hand the flooder a write of ours for every request of theirs.
    private final Cache<String, AtomicInteger> mailQuota = Caffeine.newBuilder()
        .expireAfterWrite(MAIL_QUOTA_WINDOW)
        .maximumSize(10_000)
        .build();

    private final Cache<String, AtomicInteger> dailyMailQuota = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofDays(1))
        .maximumSize(10_000)
        .build();

    private final Cache<String, AtomicInteger> unverifiedMail = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofDays(1))
        .build();

    public AuthService(
            UserRepository userRepository,
            AuthTokenRepository authTokenRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            AuthMailService authMailService,
            AdminEmailConfig adminEmailConfig,
            MessageService msg,
            PasswordPolicyValidator passwordPolicy,
            PlatformTransactionManager transactionManager) {
        this.userRepository = userRepository;
        this.authTokenRepository = authTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.authMailService = authMailService;
        this.adminEmailConfig = adminEmailConfig;
        this.msg = msg;
        this.passwordPolicy = passwordPolicy;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    // Intentionally NOT @Transactional, for the same reason as login below: the password policy calls
    // Have I Been Pwned over the network (up to a 3s timeout), and a transaction would pin a Hikari
    // connection for that entire wait. A slow or unreachable HIBP would then drain the small pool from
    // an endpoint anyone can hit, taking down every DB-backed request with it. The policy check runs
    // first, before any DB work, and the remaining writes are independent enough for per-call
    // auto-commit: a failure between saving the user and issuing the verification token leaves an
    // unverified account, which the "resend verification" flow already recovers.
    public MessageResponse register(RegisterRequest request) {
        // Before any DB access — this is the slow, network-bound check.
        passwordPolicy.validate(request.password(), request.email(), request.firstName(), request.lastName());

        if (userRepository.existsByEmailIgnoreCase(request.email())) {
            throw new IllegalArgumentException(msg.get("auth.email.exists"));
        }
        // Before the account is created: one whose verification mail never went out is useless to its owner.
        if (!claimUnverifiedMail()) {
            throw new IllegalStateException(msg.get("auth.register.unavailable"));
        }

        User user = new User(
            request.email(),
            request.firstName(),
            request.lastName(),
            request.phone()
        );
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setPreferredLanguage(resolveLanguage(request.preferredLanguage()));
        // Privacy policy consent is required (@AssertTrue validation) — we record the acceptance moment (GDPR).
        user.setPrivacyAcceptedAt(Instant.now());
        // Marketing consent is voluntary (opt-in) — the field is optional (may be absent) → null is treated as no consent.
        if (Boolean.TRUE.equals(request.acceptedMarketing())) {
            user.setMarketingConsentAt(Instant.now());
        }

        if (adminEmailConfig.isAdminEmail(user.getEmail())) {
            user.setRole(UserRole.ADMIN);
            log.info("AUTO-ADMIN-PROMOTION: {} promoted to ADMIN during registration", MailDispatcher.maskAddress(user.getEmail()));
        }

        try {
            userRepository.save(user);
        } catch (DataIntegrityViolationException e) {
            // Two submissions of the same address racing past the existence check above (a double click,
            // or the client retrying a request that already landed) hit the users.email UNIQUE index.
            // Report it as the ordinary "this e-mail is taken" 400, not a 500.
            log.debug("Registration lost the race on a duplicate e-mail: {}", MailDispatcher.maskAddress(user.getEmail()));
            throw new IllegalArgumentException(msg.get("auth.email.exists"));
        }
        log.info("User registered: {}", MailDispatcher.maskAddress(user.getEmail()));

        sendVerificationEmail(user);

        return new MessageResponse(msg.get("auth.register.success"));
    }

    // Intentionally NOT @Transactional: a transaction would pin a Hikari connection for the whole
    // method, including the ~100ms+ BCrypt comparison. Under a login flood that starves the small
    // pool (idle-in-transaction connections), cascading 500s to every DB-backed endpoint. The writes go in
    // a short transaction of their own, opened only once BCrypt is done.
    public AuthTokensResponse login(LoginRequest request) {
        User user = userRepository.findByEmailIgnoreCase(request.email()).orElse(null);
        if (user == null) {
            // Dummy comparison so the response time does not reveal the account's existence.
            passwordEncoder.matches(request.password(), DUMMY_PASSWORD_HASH);
            throw new IllegalArgumentException(msg.get("auth.login.invalid"));
        }

        if (user.getPasswordHash() == null) {
            throw new IllegalArgumentException(msg.get("auth.login.oauth"));
        }

        // The password is checked BEFORE the lockout is reported, and that order is the whole point.
        //
        // Reporting the lockout first made this endpoint the one place in the application that
        // answers "does this address have an account". Every other anti-enumeration path is
        // deliberate and documented — forgot-password, resend-verification and the marketing
        // unsubscribe all reply identically whether or not the account exists, and claimMailQuota
        // stays silent for the same reason. Here five wrong guesses were enough: an existing account
        // then answered "locked for N minutes" while an unknown address kept answering "invalid".
        //
        // Checking the secret first means the lockout notice only ever reaches somebody who already
        // proved they know the password, so it tells them nothing they did not have. To everyone
        // else a locked account, a live account with the wrong password and an address with no
        // account are one answer. The timing matches too: this branch runs BCrypt exactly like the
        // unlocked one, and an unknown address already pays for the dummy comparison above.
        //
        // The lockout itself is unchanged — it still refuses, and the counter still does not move
        // while the account is locked, so attempts cannot stack the window past 15 minutes.
        boolean passwordMatches = passwordEncoder.matches(request.password(), user.getPasswordHash());

        if (user.isAccountLocked()) {
            log.warn("Login attempt for locked account: {}", MailDispatcher.maskAddress(request.email()));
            if (passwordMatches) {
                throw new IllegalStateException(msg.get("auth.login.locked", user.getRemainingLockoutMinutes()));
            }
            throw new IllegalArgumentException(msg.get("auth.login.invalid"));
        }

        if (!passwordMatches) {
            log.debug("Invalid password attempt for: {}", MailDispatcher.maskAddress(request.email()));
            transaction.executeWithoutResult(status -> countFailedAttempt(user));
            throw new IllegalArgumentException(msg.get("auth.login.invalid"));
        }

        if (!user.isEmailVerified()) {
            throw new IllegalStateException(msg.get("auth.email.not.verified"));
        }

        // Hashes made at a lower cost (before BCRYPT_STRENGTH was raised) are redone now, while the
        // plain password is at hand — otherwise they would stay weak until the next password change.
        // Only after every check above, so a refused login never rewrites the hash.
        String strongerHash = passwordEncoder.upgradeEncoding(user.getPasswordHash())
            ? passwordEncoder.encode(request.password()) : null;

        return Objects.requireNonNull(transaction.execute(status -> completeLogin(user, request.password(), strongerHash)));
    }

    /**
     * Everything a login writes, on a freshly read and locked row. {@code checked} was read before the slow
     * BCrypt comparison; saving that copy would undo whatever happened to the account in the meantime — a
     * password reset, a role taken away. The lock also settles the order against a reset: either this login
     * commits first and the reset deletes its refresh token, or it sees the new hash and is refused.
     */
    private AuthTokensResponse completeLogin(User checked, String password, @Nullable String strongerHash) {
        User user = userRepository.findByIdForUpdate(checked.getId())
            .orElseThrow(() -> new IllegalArgumentException(msg.get("auth.login.invalid")));
        boolean sameHash = Objects.equals(user.getPasswordHash(), checked.getPasswordHash());
        // A different hash is not always a different password: a parallel login may have just strengthened it.
        if (!sameHash && !passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new IllegalArgumentException(msg.get("auth.login.invalid"));
        }
        if (user.isAccountLocked()) {
            throw new IllegalStateException(msg.get("auth.login.locked", user.getRemainingLockoutMinutes()));
        }

        if (strongerHash != null && sameHash) {
            user.setPasswordHash(strongerHash);
        }
        user.resetFailedLoginAttempts();
        if (!user.isAdmin() && adminEmailConfig.isAdminEmail(user.getEmail())) {
            user.setRole(UserRole.ADMIN);
            log.info("AUTO-ADMIN-PROMOTION: {} promoted to ADMIN during login", MailDispatcher.maskAddress(user.getEmail()));
        }
        userRepository.save(user);

        log.info("User logged in: {}", MailDispatcher.maskAddress(user.getEmail()));
        return generateTokens(user);
    }

    /** Counts on the locked row, so guesses sent in parallel are all counted. */
    private void countFailedAttempt(User checked) {
        User user = userRepository.findByIdForUpdate(checked.getId()).orElse(null);
        // Locked by a parallel guess (more must not extend the window), or the password has just been replaced.
        if (user == null || user.isAccountLocked()
                || !Objects.equals(user.getPasswordHash(), checked.getPasswordHash())) {
            return;
        }
        user.incrementFailedLoginAttempts();
        userRepository.save(user);
        if (user.isAccountLocked()) {
            // Logged, not reported: the caller has just got the password wrong, so telling them about
            // the lock would confirm that the account exists.
            log.warn("Account locked due to failed attempts: {}", MailDispatcher.maskAddress(user.getEmail()));
        }
    }

    @Transactional
    public MessageResponse verifyEmail(String token) {
        String tokenHash = jwtService.hashToken(token);

        AuthToken authToken = authTokenRepository.findValidToken(tokenHash, TokenType.EMAIL_VERIFICATION, Instant.now())
            .orElseThrow(() -> new IllegalArgumentException(msg.get("auth.verify.invalid")));

        User user = authToken.getUser();
        user.markEmailVerified();
        authToken.markAsUsed();

        userRepository.save(user);
        authTokenRepository.save(authToken);

        authMailService.sendWelcomeEmail(user);
        authMailService.sendNewUserAdminNotification(user);

        log.info("Email verified for: {}", MailDispatcher.maskAddress(user.getEmail()));
        return new MessageResponse(msg.get("auth.verify.success"));
    }

    @Transactional
    public MessageResponse resendVerification(ResendVerificationRequest request) {
        User user = userRepository.findByEmailIgnoreCase(request.email()).orElse(null);

        // Always the same message — we do not reveal whether the account exists, is already verified,
        // or whether a cooldown is in progress (anti-enumeration). We send the email only when actually needed.
        boolean shouldSend = user != null
            && !user.isEmailVerified()
            && !authTokenRepository.hasRecentUnusedToken(user.getId(), TokenType.EMAIL_VERIFICATION, Instant.now().minus(RESEND_COOLDOWN));

        if (shouldSend && claimMailQuota(user.getEmail()) && claimUnverifiedMail()) {
            sendVerificationEmail(user);
        }

        return new MessageResponse(msg.get("auth.resend.success"));
    }

    @Transactional
    public MessageResponse forgotPassword(ForgotPasswordRequest request) {
        User user = userRepository.findByEmailIgnoreCase(request.email()).orElse(null);

        // A uniform message regardless of account existence, OAuth login (no password),
        // or cooldown (anti-enumeration). We send the email only when actually needed.
        boolean shouldSend = user != null
            && user.getPasswordHash() != null
            && !authTokenRepository.hasRecentUnusedToken(user.getId(), TokenType.PASSWORD_RESET, Instant.now().minus(RESEND_COOLDOWN));

        if (shouldSend && claimMailQuota(user.getEmail())
                && (user.isEmailVerified() || claimUnverifiedMail())) {
            sendPasswordResetEmail(user);
        }

        return new MessageResponse(msg.get("auth.forgot.success"));
    }

    /**
     * Takes one slot off the hourly and the daily per-address allowance; false means the allowance is spent and the
     * caller must not send. Counted only where a message would really go out, so probing addresses that
     * have no account costs nothing — and the answer to the caller never changes either way, because a
     * "you have had enough mail" response would be the enumeration oracle these endpoints avoid.
     *
     * @param email the address stored on the account, never the one typed in: the database matches several
     *              spellings to one account (a dotless i, a long s), and each would get an allowance of its own
     */
    private boolean claimMailQuota(String email) {
        String key = email.trim().toLowerCase(Locale.ROOT);
        int used = mailQuota.get(key, k -> new AtomicInteger(0)).incrementAndGet();
        // The daily count moves only with a message that the hourly one lets through.
        if (used > MAIL_QUOTA_PER_ADDRESS
                || dailyMailQuota.get(key, k -> new AtomicInteger(0)).incrementAndGet() > MAIL_QUOTA_PER_ADDRESS_DAILY) {
            log.warn("Suppressed an auth e-mail: per-address quota spent for {}", MailDispatcher.maskAddress(key));
            return false;
        }
        return true;
    }

    /** Takes one message off the daily allowance shared by all unconfirmed addresses; false means it is spent. */
    private boolean claimUnverifiedMail() {
        int used = unverifiedMail.get("all", k -> new AtomicInteger(0)).incrementAndGet();
        if (used > UNVERIFIED_MAIL_PER_DAY) {
            log.warn("Suppressed an e-mail to an unverified address: the daily allowance is spent");
            return false;
        }
        return true;
    }

    // Stays @Transactional even though passwordPolicy.validate makes the same network call as in register:
    // the personal-data check needs the account behind the token, so validation cannot run before the
    // lookup, and splitting this into read/validate/write transactions buys little here. Unlike register,
    // this path is not floodable — it requires a valid single-use token from an e-mail we sent, on top of
    // the per-IP limit on /api/auth/. Revisit if password resets ever become a hot path.
    @Transactional
    public MessageResponse resetPassword(ResetPasswordRequest request) {
        String tokenHash = jwtService.hashToken(request.token());

        AuthToken authToken = authTokenRepository.findValidToken(tokenHash, TokenType.PASSWORD_RESET, Instant.now())
            .orElseThrow(() -> new IllegalArgumentException(msg.get("auth.reset.invalid")));

        User user = authToken.getUser();
        passwordPolicy.validate(request.newPassword(), user.getEmail(), user.getFirstName(), user.getLastName());
        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
        // A password reset confirms mailbox access → we lift any account lockout
        // (after 5 failed attempts) so the user can log in right away.
        user.resetFailedLoginAttempts();
        // Flushed before the deletions: the update takes the row lock, so a login still running with the old
        // password has either stored its token (deleted below) or will see the new hash and be refused.
        userRepository.saveAndFlush(user);
        // Asked again now that the row is ours: the link may have been used or revoked since the check above,
        // which the breached-password lookup and BCrypt can put seconds back. Throwing undoes the update.
        if (authTokenRepository.findValidToken(tokenHash, TokenType.PASSWORD_RESET, Instant.now()).isEmpty()) {
            throw new IllegalArgumentException(msg.get("auth.reset.invalid"));
        }

        // Invalidate all refresh tokens for this user (force re-login on all devices)
        authTokenRepository.deleteByUserIdAndTokenType(user.getId(), TokenType.REFRESH_TOKEN);
        // This link and every other one still waiting in the mailbox: each could set the password again.
        authTokenRepository.deleteByUserIdAndTokenType(user.getId(), TokenType.PASSWORD_RESET);

        authMailService.sendPasswordChangedNotification(user);

        log.info("Password reset for: {}", MailDispatcher.maskAddress(user.getEmail()));
        return new MessageResponse(msg.get("auth.reset.success"));
    }

    /**
     * ⚠️ {@code noRollbackFor}: the reuse branch below revokes every session and THEN throws — under
     * the default rollback rule the revocation would be undone by the very exception announcing it.
     */
    @Transactional(noRollbackFor = InvalidRefreshTokenException.class)
    public AuthTokensResponse refreshTokens(RefreshTokenRequest request) {
        String refreshToken = request.refreshToken();

        if (!jwtService.validateToken(refreshToken)) {
            throw new InvalidRefreshTokenException(msg.get("auth.refresh.invalid"));
        }

        if (!jwtService.isRefreshToken(refreshToken)) {
            throw new InvalidRefreshTokenException(msg.get("auth.refresh.invalid.type"));
        }

        // Verify refresh token exists in database (not revoked). A token rotated within the
        // grace window is still accepted — see findRefreshableToken.
        String tokenHash = jwtService.hashToken(refreshToken);
        Instant now = Instant.now();
        AuthToken storedToken = authTokenRepository
            .findRefreshableToken(tokenHash, TokenType.REFRESH_TOKEN, now, now.minus(REFRESH_ROTATION_GRACE))
            .orElseThrow(() -> {
                revokeOnReuse(tokenHash);
                return new InvalidRefreshTokenException(msg.get("auth.refresh.revoked"));
            });

        User user = storedToken.getUser();

        // Invalidate old refresh token (rotation). Only on first use — the grace window counts
        // from the first rotation, so the token truly dies 30s after it, not later.
        if (storedToken.getUsedAt() == null) {
            storedToken.markAsUsed();
            authTokenRepository.save(storedToken);
        }

        log.debug("Tokens refreshed for: {}", MailDispatcher.maskAddress(user.getEmail()));
        return generateTokens(user);
    }

    /**
     * A refresh token that is not refreshable but DOES exist and was already used, past the grace
     * window, is a token replayed after rotation — either a thief using the copy, or the owner
     * using it after the thief rotated it. Neither can be told from the other, so every session of
     * that person ends: the owner logs in again, the thief does not get to. (An expired or unknown
     * token is not reuse and changes nothing.)
     */
    private void revokeOnReuse(String tokenHash) {
        authTokenRepository.findByTokenHashAndTokenType(tokenHash, TokenType.REFRESH_TOKEN)
            .filter(token -> token.getUsedAt() != null && token.getExpiresAt().isAfter(Instant.now()))
            .ifPresent(token -> {
                User user = token.getUser();
                log.warn("REFRESH-TOKEN-REUSE: rotated refresh token presented again, all sessions revoked for user {}", user.getId());
                authTokenRepository.deleteByUserIdAndTokenType(user.getId(), TokenType.REFRESH_TOKEN);
            });
    }

    /**
     * Logging out deletes the row. Marking it used left it refreshable for the rotation grace window,
     * so the session outlived the click — and a stale tab refreshing after it would now read as reuse
     * and end every other session of that person.
     */
    @Transactional
    public void logout(String refreshToken) {
        String tokenHash = jwtService.hashToken(refreshToken);
        authTokenRepository.findByTokenHashAndTokenType(tokenHash, TokenType.REFRESH_TOKEN)
            .ifPresent(authTokenRepository::delete);
    }

    private AuthTokensResponse generateTokens(User user) {
        String accessToken = jwtService.generateAccessToken(user);
        String refreshToken = jwtService.generateRefreshToken(user);

        // Store refresh token hash in database for revocation capability
        String refreshTokenHash = jwtService.hashToken(refreshToken);
        Instant refreshExpiration = Instant.now().plusMillis(jwtService.getRefreshTokenExpirationMs());

        AuthToken storedRefreshToken = new AuthToken(user, refreshTokenHash, TokenType.REFRESH_TOKEN, refreshExpiration);
        authTokenRepository.save(storedRefreshToken);

        return new AuthTokensResponse(
            accessToken,
            refreshToken,
            jwtService.getAccessTokenExpirationSeconds()
        );
    }

    /**
     * Warns people whose unconfirmed account goes on the next nightly run, with a link that confirms it.
     * The band is one day wide and the job runs daily, so each account falls into it exactly once —
     * which is why no "reminder sent" marker is stored.
     *
     * @param now taken explicitly so the band can be tested without waiting a week
     * @return the number of reminders handed over for sending
     */
    @Transactional
    public int sendVerificationReminders(Instant now, int retentionDays) {
        List<User> due = userRepository.findUnverifiedWithoutActivity(
            now.minus(Duration.ofDays(retentionDays)), now.minus(Duration.ofDays(retentionDays - 1L)));
        if (due.isEmpty()) {
            return 0;
        }
        List<AuthMailService.VerificationReminder> reminders = due.stream()
            .takeWhile(user -> claimUnverifiedMail())
            .map(user -> new AuthMailService.VerificationReminder(user.getEmail(), user.getFirstName(),
                user.getPreferredLanguage(), issueVerificationToken(user, REMINDER_LINK_EXPIRATION)))
            .toList();
        if (!reminders.isEmpty()) {
            authMailService.sendVerificationReminders(reminders);
        }
        return reminders.size();
    }

    private void sendVerificationEmail(User user) {
        authMailService.sendVerificationEmail(user, issueVerificationToken(user, EMAIL_VERIFICATION_EXPIRATION));
    }

    /** Returns the raw token for the mail; only its hash is stored. */
    private String issueVerificationToken(User user, Duration lifetime) {
        String token = jwtService.generateSecureToken();
        authTokenRepository.save(new AuthToken(user, jwtService.hashToken(token),
            TokenType.EMAIL_VERIFICATION, Instant.now().plus(lifetime)));
        return token;
    }

    private void sendPasswordResetEmail(User user) {
        String token = jwtService.generateSecureToken();
        String tokenHash = jwtService.hashToken(token);
        Instant expiration = Instant.now().plus(PASSWORD_RESET_EXPIRATION);

        AuthToken authToken = new AuthToken(user, tokenHash, TokenType.PASSWORD_RESET, expiration);
        authTokenRepository.save(authToken);

        authMailService.sendPasswordResetEmail(user, token);
    }

    private String resolveLanguage(String requested) {
        if (requested != null && SUPPORTED_LANGUAGES.contains(requested)) {
            return requested;
        }
        return "pl";
    }
}
