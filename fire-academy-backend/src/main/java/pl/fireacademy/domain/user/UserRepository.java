package pl.fireacademy.domain.user;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface UserRepository extends JpaRepository<User, UUID> {

    Optional<User> findByEmail(String email);

    // Reads the current row and holds it until the transaction ends. Call it before the user is loaded in that
    // transaction: an entity already in the persistence context keeps the values it was read with.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") UUID id);

    /** Every avatar an account still points at — the other half of the orphan sweep. */
    @Query("SELECT u.avatarFilename FROM User u WHERE u.avatarFilename IS NOT NULL")
    Set<String> findAllAvatarFilenames();

    // Full list (e.g. "send to everyone" email) — not paginated.
    List<User> findAllByOrderByCreatedAtDesc();

    // Recipients of a marketing email — only people with active consent (opt-in). Not paginated.
    List<User> findAllByMarketingConsentAtIsNotNullOrderByCreatedAtDesc();

    // Unsubscribe from the link in the email — without logging in, by the user's stable token.
    Optional<User> findByMarketingUnsubscribeToken(UUID token);

    // Search by a fragment of first name, last name, or email (case-insensitive), paginated.
    @Query("""
        SELECT u FROM User u
        WHERE LOWER(u.firstName) LIKE LOWER(CONCAT('%', :q, '%'))
           OR LOWER(u.lastName)  LIKE LOWER(CONCAT('%', :q, '%'))
           OR LOWER(u.email)     LIKE LOWER(CONCAT('%', :q, '%'))
        """)
    Page<User> searchByPhrase(@Param("q") String q, Pageable pageable);

    // Variants excluding hidden accounts (technical/developer) — used when the list of excluded
    // emails is non-empty; they keep counters and pagination consistent (filter in SQL, not on the Java side).
    // :excluded must contain emails stored in lowercase.
    @Query("""
        SELECT u FROM User u
        WHERE LOWER(u.email) NOT IN :excluded
        """)
    Page<User> findAllExcludingEmails(@Param("excluded") Collection<String> excluded, Pageable pageable);

    @Query("""
        SELECT u FROM User u
        WHERE (LOWER(u.firstName) LIKE LOWER(CONCAT('%', :q, '%'))
            OR LOWER(u.lastName)  LIKE LOWER(CONCAT('%', :q, '%'))
            OR LOWER(u.email)     LIKE LOWER(CONCAT('%', :q, '%')))
          AND LOWER(u.email) NOT IN :excluded
        """)
    Page<User> searchByPhraseExcludingEmails(@Param("q") String q,
                                             @Param("excluded") Collection<String> excluded,
                                             Pageable pageable);

    // Search box for adding a user to a training slot (admin-add) — list, not paginated.
    @Query("""
        SELECT u FROM User u
        WHERE LOWER(u.email) LIKE LOWER(CONCAT('%', :q, '%'))
           OR LOWER(u.firstName) LIKE LOWER(CONCAT('%', :q, '%'))
           OR LOWER(u.lastName) LIKE LOWER(CONCAT('%', :q, '%'))
           OR LOWER(CONCAT(u.firstName, ' ', u.lastName)) LIKE LOWER(CONCAT('%', :q, '%'))
        ORDER BY u.firstName ASC, u.lastName ASC
        """)
    List<User> searchByNameOrEmail(@Param("q") String q, Pageable pageable);

    // Roster of 1-on-1 coaching clients. Backed by the partial index from V29.
    List<User> findByAthleteTrueOrderByFirstNameAscLastNameAsc();

    // We treat emails case-insensitively (like all mail providers),
    // to avoid duplicate accounts and failed logins due to different letter casing.
    Optional<User> findByEmailIgnoreCase(String email);

    Optional<User> findByOauthProviderAndOauthId(String oauthProvider, String oauthId);

    // Abandoned accounts after OAuth login: created (Google supplies name/email) but never completed
    // with a privacy-policy consent. We limit this to OAuth accounts (oauth_provider != NULL) — email/password
    // accounts have consent set at registration, and old accounts from before the privacy_accepted_at migration
    // also have NULL and must NOT be caught here. For automatic cleanup (GDPR — we don't keep data without consent).
    List<User> findByOauthProviderIsNotNullAndPrivacyAcceptedAtIsNullAndCreatedAtBefore(Instant cutoff);

    /**
     * Accounts registered in {@code [from, before)} whose address was never confirmed and that nobody
     * else relies on. Serves both the reminder (one-day band) and the deletion (everything older).
     * <p>
     * An admin can sign an unconfirmed person up for an event or a training slot, and such a person may
     * well turn up and pay — so any enrollment, past or future, keeps the account, as does a 1-on-1
     * plan (also a hidden one: clearing the flag keeps the rows). An unconfirmed admin is an
     * ADMIN_EMAIL address that never finished registering, which is a matter for a human.
     */
    @Query("""
        SELECT u FROM User u
        WHERE u.emailVerified = false
          AND u.createdAt >= :from AND u.createdAt < :before
          AND u.role <> pl.fireacademy.domain.user.UserRole.ADMIN
          AND u.athlete = false
          AND NOT EXISTS (SELECT 1 FROM Enrollment e WHERE e.user = u)
          AND NOT EXISTS (SELECT 1 FROM TrainingEnrollment te WHERE te.user = u)
          AND NOT EXISTS (SELECT 1 FROM PersonalTraining pt WHERE pt.athlete = u)
        """)
    List<User> findUnverifiedWithoutActivity(@Param("from") Instant from, @Param("before") Instant before);

    boolean existsByEmail(String email);

    boolean existsByEmailIgnoreCase(String email);
}
