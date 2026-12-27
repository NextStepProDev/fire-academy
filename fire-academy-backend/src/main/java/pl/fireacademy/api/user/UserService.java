package pl.fireacademy.api.user;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import pl.fireacademy.api.NotFoundException;
import pl.fireacademy.api.trainingcalendar.TrainingPhotoService;
import pl.fireacademy.config.AdminEmailConfig;
import pl.fireacademy.config.CacheConfig;
import pl.fireacademy.domain.auth.AuthTokenRepository;
import pl.fireacademy.domain.auth.TokenType;
import pl.fireacademy.domain.enrollment.EnrollmentErasureService;
import pl.fireacademy.domain.user.User;
import pl.fireacademy.domain.user.UserRepository;
import pl.fireacademy.domain.user.UserRole;
import pl.fireacademy.infrastructure.i18n.MessageService;
import pl.fireacademy.infrastructure.mail.EnrollmentMailService;
import pl.fireacademy.infrastructure.security.JwtAuthenticationFilter;
import pl.fireacademy.infrastructure.security.PasswordPolicyValidator;
import pl.fireacademy.infrastructure.storage.FileStorageService;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class UserService {
    static final String AVATAR_FOLDER = "avatars";

    private final UserRepository userRepository;
    private final AuthTokenRepository authTokenRepository;
    private final EnrollmentErasureService enrollmentErasureService;
    private final EnrollmentMailService enrollmentMailService;
    private final PasswordEncoder passwordEncoder;
    private final MessageService msg;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final FileStorageService fileStorageService;
    private final AdminEmailConfig adminEmailConfig;
    private final PasswordPolicyValidator passwordPolicy;
    private final TrainingEnrollmentService trainingEnrollmentService;
    private final TrainingPhotoService trainingPhotoService;
    private final PasswordAttempts passwordAttempts;
    private final TransactionTemplate transaction;

    public UserService(UserRepository userRepository, AuthTokenRepository authTokenRepository,
                       EnrollmentErasureService enrollmentErasureService, EnrollmentMailService enrollmentMailService,
                       PasswordEncoder passwordEncoder, MessageService msg, JwtAuthenticationFilter jwtAuthenticationFilter,
                       FileStorageService fileStorageService, AdminEmailConfig adminEmailConfig,
                       PasswordPolicyValidator passwordPolicy, TrainingEnrollmentService trainingEnrollmentService,
                       TrainingPhotoService trainingPhotoService, PasswordAttempts passwordAttempts,
                       PlatformTransactionManager transactionManager) {
        this.userRepository = userRepository;
        this.authTokenRepository = authTokenRepository;
        this.enrollmentErasureService = enrollmentErasureService;
        this.enrollmentMailService = enrollmentMailService;
        this.passwordEncoder = passwordEncoder;
        this.msg = msg;
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.fileStorageService = fileStorageService;
        this.adminEmailConfig = adminEmailConfig;
        this.passwordPolicy = passwordPolicy;
        this.trainingEnrollmentService = trainingEnrollmentService;
        this.trainingPhotoService = trainingPhotoService;
        this.passwordAttempts = passwordAttempts;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public UserDtos.UserResponse getMe(UUID userId) {
        User user = userRepository.findById(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        return toResponse(user);
    }

    @Transactional
    public UserDtos.UserResponse updateMe(UUID userId, UserDtos.UpdateUserRequest request) {
        User user = userRepository.findById(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        user.setFirstName(request.firstName());
        user.setLastName(request.lastName());
        user.setPhone(request.phone());
        userRepository.save(user);
        jwtAuthenticationFilter.evictUser(userId);
        return toResponse(user);
    }

    // Intentionally NOT @Transactional, like AuthService.login: BCrypt and the breached-password lookup are
    // slow, and counting a wrong password needs a connection of its own. Inside a transaction every such
    // request held one connection while waiting for a second, so eight at once emptied the pool and the
    // whole application stood still until the wait timed out.
    public void changePassword(UUID userId, UserDtos.ChangePasswordRequest request) {
        User user = userRepository.findById(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        if (user.getPasswordHash() == null) {
            throw new IllegalStateException(msg.get("user.password.oauth"));
        }
        requireCurrentPassword(user, request.currentPassword());
        passwordPolicy.validate(request.newPassword(), user.getEmail(), user.getFirstName(), user.getLastName());
        String newHash = passwordEncoder.encode(request.newPassword());
        transaction.executeWithoutResult(status -> {
            User current = reloadWithSamePassword(user);
            current.setPasswordHash(newHash);
            current.resetFailedLoginAttempts();
            // Flushed first: the update takes the row lock, so a login still running with the old password has
            // either committed its token (deleted below) or will see the new hash and be refused.
            userRepository.saveAndFlush(current);
            // Changing the password is how a user secures a compromised account, so it must also cut the
            // sessions the attacker holds: drop every refresh token (same as a password reset does). Without
            // this a stolen refresh token stayed usable for its full 7-day lifetime after the "fix".
            authTokenRepository.deleteByUserIdAndTokenType(userId, TokenType.REFRESH_TOKEN);
            // A reset link requested earlier could otherwise still replace the new password.
            authTokenRepository.deleteByUserIdAndTokenType(userId, TokenType.PASSWORD_RESET);
        });
        jwtAuthenticationFilter.evictUser(userId);
    }

    @Caching(evict = {
            @CacheEvict(value = CacheConfig.EVENTS, allEntries = true),
            @CacheEvict(value = CacheConfig.EVENT, allEntries = true)
    })
    // Not @Transactional for the same reason as changePassword; the deletion itself runs in one below.
    public void deleteMe(UUID userId, UserDtos.DeleteAccountRequest request) {
        User user = userRepository.findById(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        if (user.getPasswordHash() != null) {
            requireCurrentPassword(user, request.password());
        }
        transaction.executeWithoutResult(status -> deleteOwnAccount(reloadWithSamePassword(user)));
    }

    private void deleteOwnAccount(User user) {
        // We capture the data for the notification before deletion (after delete the entity is detached).
        String fullName = user.getFullName();
        String email = user.getEmail();
        var erasure = eraseAndDeleteAccount(user);

        // Self-service account deletion — the organizer wouldn't otherwise learn about it. Always one summary email
        // (when deleting from the admin panel the admin already knows the result); when spots on future events were
        // freed, we attach their list.
        List<String> eventLines = erasure.freedEvents().stream()
                .map(ev -> ev.getDisplayName() + " — " + EnrollmentMailService.formatSchedule(ev))
                .toList();
        enrollmentMailService.sendAccountSelfDeletedNotification(fullName, email, eventLines);
    }

    /**
     * Automatic cleanup of abandoned OAuth accounts: created at login (Google passes
     * name/e-mail) that never accepted the privacy policy and are older than the threshold. GDPR —
     * since the user did not finalize consent and never came back, we have no basis to keep storing their data.
     * Invoked by a scheduler. Returns the number of deleted accounts.
     */
    @Caching(evict = {
            @CacheEvict(value = CacheConfig.EVENTS, allEntries = true),
            @CacheEvict(value = CacheConfig.EVENT, allEntries = true)
    })
    @Transactional
    public int purgeAbandonedUnconsentedAccounts(int olderThanDays) {
        Instant cutoff = Instant.now().minus(Duration.ofDays(olderThanDays));
        List<User> abandoned = userRepository
                .findByOauthProviderIsNotNullAndPrivacyAcceptedAtIsNullAndCreatedAtBefore(cutoff);
        // Abandoned accounts have no enrollments (the backend blocks enrollment without consent), so we don't send
        // freed-spot notifications — just delete the data.
        abandoned.forEach(this::eraseAndDeleteAccount);
        return abandoned.size();
    }

    /**
     * Deletes accounts whose e-mail address was not confirmed within the retention period. Nobody can
     * sign in to such an account, so its owner cannot delete it either, and the address may belong to
     * someone who never registered. No mail to that address: the reminder a day earlier
     * ({@code AuthService.sendVerificationReminders}) already announced this.
     *
     * @param now taken explicitly so the period can be tested without waiting a week
     * @return the number of deleted accounts
     */
    @Transactional
    public int purgeUnverifiedAccounts(Instant now, int retentionDays) {
        List<User> expired = userRepository.findUnverifiedWithoutActivity(
                Instant.EPOCH, now.minus(Duration.ofDays(retentionDays)));
        expired.forEach(this::eraseAndDeleteAccount);
        return expired.size();
    }

    /**
     * The same lockout as login (5 wrong → 15 minutes): refused while locked, counted when wrong,
     * reset once the password change goes through. Without it these endpoints were an unlimited
     * password oracle for anyone holding a stolen access token. The count is written by
     * {@link PasswordAttempts}.
     *
     * <p>⚠️ Call it with no transaction open: it runs BCrypt and may need a second connection.
     *
     * <p>The lock is reported before the password is checked, the reverse of login. Login checks
     * first so the lockout notice cannot reveal that an address has an account; here the caller is
     * already signed in as this account, so there is nothing left to reveal.
     */
    private void requireCurrentPassword(User user, @org.jspecify.annotations.Nullable String password) {
        if (user.isAccountLocked()) {
            throw new IllegalStateException(msg.get("auth.login.locked", user.getRemainingLockoutMinutes()));
        }
        if (password == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            User counted = passwordAttempts.recordFailure(user.getId());
            if (counted.isAccountLocked()) {
                throw new IllegalStateException(msg.get("auth.login.locked", counted.getRemainingLockoutMinutes()));
            }
            throw new IllegalArgumentException(msg.get("user.password.invalid"));
        }
    }

    /**
     * The account as it is now, inside the caller's transaction. The password was checked against an
     * earlier read, so a reset that landed in between must win: whoever knew the old one is refused.
     * So must a lock: of many guesses sent at once, the right one may not pass after the others used up the limit.
     */
    private User reloadWithSamePassword(User checked) {
        User current = userRepository.findByIdForUpdate(checked.getId())
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        if (!Objects.equals(current.getPasswordHash(), checked.getPasswordHash())) {
            throw new IllegalArgumentException(msg.get("user.password.invalid"));
        }
        if (current.getPasswordHash() != null && current.isAccountLocked()) {
            throw new IllegalStateException(msg.get("auth.login.locked", current.getRemainingLockoutMinutes()));
        }
        return current;
    }

    // The shared "tail" of account deletion: anonymizing/freeing enrollments (GDPR), deleting the avatar,
    // tokens, the account itself, and eviction from the JWT filter cache. Call within a transaction, after permission checks.
    private EnrollmentErasureService.ErasureResult eraseAndDeleteAccount(User user) {
        UUID userId = user.getId();
        // Training subscriptions go with the account — notify the organizer of the freed spots and remove
        // them first, exactly like a cancellation would (no-op when the user has none).
        trainingEnrollmentService.closeSubscriptionsBeforeAccountDeletion(userId);
        // Future enrollments are freed, past ones anonymized — BEFORE deleting the account
        // (after delete the FK nulls user_id and the enrollments can't be found). Shared logic with the admin panel.
        var erasure = enrollmentErasureService.eraseForUser(userId);
        // Comment photos live on disk, and the rows pointing at them go through the DB cascade
        // without Hibernate loading them — so nothing else would ever unlink these files.
        trainingPhotoService.purgeForUser(userId);
        if (user.getAvatarFilename() != null) {
            fileStorageService.delete(AVATAR_FOLDER, user.getAvatarFilename());
        }
        authTokenRepository.deleteAllByUserId(userId);
        userRepository.deleteById(userId);
        // Without this, a deleted user would still authenticate from the JWT filter cache for ~60s.
        jwtAuthenticationFilter.evictUser(userId);
        return erasure;
    }

    /**
     * "Log out everywhere": deletes ALL of the user's refresh tokens, so no device can refresh its
     * session — every device drops to logged-out within ≤15 min (when its access token expires).
     * Not instant and not device-specific by design (all-or-nothing). The caller's own session is
     * affected too, so the frontend logs the user out locally as well.
     */
    @Transactional
    public void logoutAllDevices(UUID userId) {
        authTokenRepository.deleteByUserIdAndTokenType(userId, TokenType.REFRESH_TOKEN);
    }

    /**
     * Not transactional as a whole: decoding waits for a permit, and a transaction would hold one of the
     * few database connections for all that time. The file is stored first, then the name is swapped on a
     * locked row — two uploads at once must each remove the file they replace, not both the same one.
     */
    public UserDtos.UserResponse uploadAvatar(UUID userId, MultipartFile file) {
        if (!userRepository.existsById(userId)) {
            throw new NotFoundException(msg.get("error.user.not.found"));
        }
        String filename = fileStorageService.store(AVATAR_FOLDER, file);
        try {
            return Objects.requireNonNull(transaction.execute(status -> replaceAvatar(userId, filename)));
        } catch (RuntimeException e) {
            fileStorageService.delete(AVATAR_FOLDER, filename);
            throw e;
        }
    }

    private UserDtos.UserResponse replaceAvatar(UUID userId, String filename) {
        User user = userRepository.findByIdForUpdate(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        String oldFilename = user.getAvatarFilename();
        user.setAvatarFilename(filename);
        userRepository.save(user);
        if (oldFilename != null) {
            fileStorageService.delete(AVATAR_FOLDER, oldFilename);
        }
        jwtAuthenticationFilter.evictUser(userId);
        return toResponse(user);
    }

    @Transactional
    public UserDtos.UserResponse deleteAvatar(UUID userId) {
        User user = userRepository.findByIdForUpdate(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        String oldFilename = user.getAvatarFilename();
        if (oldFilename != null) {
            user.setAvatarFilename(null);
            userRepository.save(user);
            fileStorageService.delete(AVATAR_FOLDER, oldFilename);
            jwtAuthenticationFilter.evictUser(userId);
        }
        return toResponse(user);
    }

    @Transactional
    public UserDtos.UserResponse updateMarketing(UUID userId, UserDtos.UpdateMarketingRequest request) {
        User user = userRepository.findById(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        // Enabling sets the consent moment (if not already present), disabling clears it — full consent withdrawal (GDPR).
        if (request.enabled()) {
            if (!user.hasMarketingConsent()) {
                user.setMarketingConsentAt(Instant.now());
            }
        } else {
            user.setMarketingConsentAt(null);
        }
        userRepository.save(user);
        jwtAuthenticationFilter.evictUser(userId);
        return toResponse(user);
    }

    @Transactional
    public UserDtos.UserResponse submitConsents(UUID userId, UserDtos.ConsentsRequest request) {
        User user = userRepository.findById(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        // Privacy policy mandatory until it has been accepted (completing Google accounts — GDPR).
        // Email/password accounts already have it set at registration, so we don't enforce it again here.
        if (!user.hasPrivacyAccepted()) {
            if (!request.acceptedPrivacy()) {
                throw new IllegalArgumentException(msg.get("validation.privacy.required"));
            }
            user.setPrivacyAcceptedAt(Instant.now());
        }
        // Marketing voluntary — we set it only when checked and not yet granted.
        if (request.acceptedMarketing() && !user.hasMarketingConsent()) {
            user.setMarketingConsentAt(Instant.now());
        }
        userRepository.save(user);
        jwtAuthenticationFilter.evictUser(userId);
        return toResponse(user);
    }

    /**
     * Records explicit consent to processing the 1-on-1 calendar's health data (GDPR art. 9(2)(a)).
     * Idempotent — re-accepting keeps the first timestamp, which is the proof of consent.
     * <p>
     * Only a coaching client can grant it: without the flag there is no calendar to consent to, and
     * storing a consent for one would leave a health-data declaration on an account that has none.
     */
    @Transactional
    public UserDtos.UserResponse grantTrainingConsent(UUID userId) {
        User user = userRepository.findById(userId)
            .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        if (!user.isAthlete()) {
            throw new NotFoundException(msg.get("athlete.not.found"));
        }
        user.grantTrainingConsent();
        userRepository.save(user);
        return toResponse(user);
    }

    private UserDtos.UserResponse toResponse(User user) {
        String avatarUrl = user.getAvatarFilename() != null
            ? "/api/files/" + AVATAR_FOLDER + "/" + user.getAvatarFilename()
            : null;
        return new UserDtos.UserResponse(
            user.getId(), user.getEmail(), user.getFirstName(), user.getLastName(),
            user.getPhone(), user.getRole().name(),
            user.getRole() == UserRole.ADMIN,
            adminEmailConfig.isAdminEmail(user.getEmail()),
            user.isEmailVerified(),
            user.hasPrivacyAccepted(), user.hasMarketingConsent(),
            user.isAthlete(), user.hasTrainingConsent(),
            user.getPreferredLanguage(), user.getPasswordHash() != null,
            user.getOauthProvider() != null, avatarUrl, user.getCreatedAt()
        );
    }
}
