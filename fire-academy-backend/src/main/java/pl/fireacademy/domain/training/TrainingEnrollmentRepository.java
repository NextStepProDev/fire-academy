package pl.fireacademy.domain.training;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TrainingEnrollmentRepository extends JpaRepository<TrainingEnrollment, UUID> {

    /**
     * The subscription, held until the transaction ends. Its row is the ONE lock of its whole ledger: marking a
     * month paid, settling a refund, cancelling and removing all take it before they read anything, so each of
     * them decides on what the previous one left behind.
     * <p>
     * Call it before the entity is loaded in that transaction: one already in the persistence context keeps the
     * values it was read with.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT te FROM TrainingEnrollment te WHERE te.id = :id")
    Optional<TrainingEnrollment> findByIdForUpdate(@Param("id") UUID id);

    /** The same lock for every subscription of one person, always in the same order so two callers cannot deadlock. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT te FROM TrainingEnrollment te WHERE te.user.id = :userId ORDER BY te.id")
    List<TrainingEnrollment> findAllByUserForUpdate(@Param("userId") UUID userId);

    /** Number of subscriptions covering a given month for a single slot. */
    @Query("""
        SELECT COUNT(te) FROM TrainingEnrollment te
        WHERE te.slot.id = :slotId
          AND te.startMonth <= :month AND (te.endMonth IS NULL OR te.endMonth >= :month)
        """)
    long countCovering(@Param("slotId") UUID slotId, @Param("month") String month);

    /** Number of subscriptions covering a month, grouped by slot (batch). */
    @Query("""
        SELECT te.slot.id, COUNT(te) FROM TrainingEnrollment te
        WHERE te.slot.id IN :slotIds
          AND te.startMonth <= :month AND (te.endMonth IS NULL OR te.endMonth >= :month)
        GROUP BY te.slot.id
        """)
    List<Object[]> countCoveringBySlotIds(@Param("slotIds") Collection<UUID> slotIds, @Param("month") String month);

    /** Whether the user already has a subscription of this slot overlapping [startMonth, endMonth] (null end = indefinite). */
    @Query("""
        SELECT COUNT(te) > 0 FROM TrainingEnrollment te
        WHERE te.user.id = :userId AND te.slot.id = :slotId
          AND (te.endMonth IS NULL OR te.endMonth >= :startMonth)
          AND (:endMonth IS NULL OR te.startMonth <= :endMonth)
        """)
    boolean existsOverlapping(@Param("userId") UUID userId, @Param("slotId") UUID slotId,
                              @Param("startMonth") String startMonth,
                              @Param("endMonth") @org.jspecify.annotations.Nullable String endMonth);

    /** Active subscriptions of the user (not ended and on non-deleted slots). */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        WHERE te.user.id = :userId
          AND te.slot.deletedAt IS NULL
          AND (te.endMonth IS NULL OR te.endMonth >= :month)
        ORDER BY te.slot.dayOfWeek ASC, te.slot.startTime ASC
        """)
    List<TrainingEnrollment> findActiveByUser(@Param("userId") UUID userId, @Param("month") String month);

    long countBySlotId(UUID slotId);

    /** Subscriptions covering a given month for a slot (admin roster). */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        WHERE te.slot.id = :slotId
          AND te.startMonth <= :month AND (te.endMonth IS NULL OR te.endMonth >= :month)
        ORDER BY te.createdAt ASC
        """)
    List<TrainingEnrollment> findCoveringForSlot(@Param("slotId") UUID slotId, @Param("month") String month);

    /** All subscriptions covering a month across every (non-deleted) slot — the monthly payment roster, grouped per user. */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        JOIN FETCH te.user u
        JOIN FETCH te.slot s
        JOIN FETCH s.eventType
        WHERE s.deletedAt IS NULL
          AND te.startMonth <= :month AND (te.endMonth IS NULL OR te.endMonth >= :month)
        ORDER BY u.lastName ASC, u.firstName ASC, s.dayOfWeek ASC, s.startTime ASC
        """)
    List<TrainingEnrollment> findAllCoveringMonth(@Param("month") String month);

    /** One user's subscriptions covering a month — for the "pay the whole month for this person" bulk action. */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        WHERE te.user.id = :userId AND te.slot.deletedAt IS NULL
          AND te.startMonth <= :month AND (te.endMonth IS NULL OR te.endMonth >= :month)
        """)
    List<TrainingEnrollment> findCoveringByUserAndMonth(@Param("userId") UUID userId, @Param("month") String month);

    /**
     * Current recipients of slot notifications: subscriptions not yet ended
     * (indefinite or ending in/after the current month, including future ones). For emails D/E.
     */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        JOIN FETCH te.user
        WHERE te.slot.id = :slotId AND (te.endMonth IS NULL OR te.endMonth >= :month)
        ORDER BY te.createdAt ASC
        """)
    List<TrainingEnrollment> findActiveSubscribersForSlot(@Param("slotId") UUID slotId, @Param("month") String month);

    /** All of a user's subscriptions (any status), newest first — for the admin training history of one person. */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        JOIN FETCH te.slot s
        JOIN FETCH s.eventType
        LEFT JOIN FETCH s.instructor
        WHERE te.user.id = :userId
        ORDER BY te.createdAt DESC
        """)
    List<TrainingEnrollment> findAllByUserWithSlot(@Param("userId") UUID userId);

    /** Everyone ever enrolled in the slot (archive of a deleted slot — contact data). */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        JOIN FETCH te.user
        WHERE te.slot.id = :slotId
        ORDER BY te.createdAt ASC
        """)
    List<TrainingEnrollment> findAllForSlotWithUser(@Param("slotId") UUID slotId);

    /** Same, for many slots at once — the deleted-slot archive lists them all on one page. */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        JOIN FETCH te.user
        WHERE te.slot.id IN :slotIds
        ORDER BY te.createdAt ASC
        """)
    List<TrainingEnrollment> findAllForSlotsWithUser(@Param("slotIds") Collection<UUID> slotIds);

    /**
     * Subscriptions covering a month, for many slots at once. The cancelled-sessions overview needs the
     * subscribers of every listed session; asked one slot at a time it costs a query per row of an archive
     * that only ever grows.
     */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        JOIN FETCH te.user
        WHERE te.slot.id IN :slotIds
          AND te.startMonth <= :month AND (te.endMonth IS NULL OR te.endMonth >= :month)
        ORDER BY te.createdAt ASC
        """)
    List<TrainingEnrollment> findCoveringForSlots(@Param("slotIds") Collection<UUID> slotIds,
                                                  @Param("month") String month);

    /**
     * Fixed-term subscriptions that have already expired (endMonth before the current month) and have not
     * received the end-of-subscription email yet. For the scheduler (email K). Cancellations have the flag = true → skipped.
     */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        JOIN FETCH te.user
        JOIN FETCH te.slot s
        WHERE te.endMonth IS NOT NULL AND te.endMonth < :month AND te.expiryNotified = false
          AND s.deletedAt IS NULL
        """)
    List<TrainingEnrollment> findExpiredNotNotified(@Param("month") String month);

    /**
     * Ended subscriptions (endMonth passed) that still carry a CREDITED refund — candidates for surplus that was
     * never consumed because the subscription ended before a future billable month could absorb it. The admin
     * "Zwroty" view filters these further by remaining balance, since part of a refund may already be spent.
     */
    @Query("""
        SELECT DISTINCT te FROM TrainingEnrollment te
        JOIN FETCH te.user
        JOIN FETCH te.slot s
        JOIN FETCH s.eventType
        WHERE te.endMonth IS NOT NULL AND te.endMonth < :month
          AND EXISTS (SELECT 1 FROM TrainingRefund r WHERE r.enrollment = te AND r.settlementType = 'CREDITED')
        """)
    List<TrainingEnrollment> findEndedWithCreditedRefund(@Param("month") String month);

    /**
     * Subscriptions of one user overlapping any month in a date range, with the whole slot graph
     * fetched. Powers the read-only recurring overlay on the personal calendar, whose page can
     * straddle two or three months — the month-at-a-time queries would need one call each, and
     * without the JOIN FETCH every slot would be a second round trip.
     * <p>
     * Months are VARCHAR(7) "YYYY-MM", so lexicographic comparison is chronological — the same trick
     * the rest of this repository uses.
     */
    @Query("""
        SELECT te FROM TrainingEnrollment te
        JOIN FETCH te.slot s
        JOIN FETCH s.eventType
        LEFT JOIN FETCH s.instructor
        WHERE te.user.id = :userId
          AND s.deletedAt IS NULL
          AND te.startMonth <= :toMonth
          AND (te.endMonth IS NULL OR te.endMonth >= :fromMonth)
        """)
    List<TrainingEnrollment> findByUserCoveringMonthRange(@Param("userId") UUID userId,
                                                          @Param("fromMonth") String fromMonth,
                                                          @Param("toMonth") String toMonth);
}
