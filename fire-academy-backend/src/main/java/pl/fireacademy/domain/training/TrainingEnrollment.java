package pl.fireacademy.domain.training;

import jakarta.persistence.*;
import org.jspecify.annotations.Nullable;
import pl.fireacademy.domain.user.User;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.UUID;

/**
 * A user's subscription to a cyclical training slot.
 * Month interval: from {@code startMonth} to {@code endMonth} (NULL = indefinite).
 * Every enrolled person is by default a "regular" — they hold their spot indefinitely until they
 * cancel themselves (from the next month) or the instructor removes them.
 */
@Entity
@Table(name = "training_enrollments")
public class TrainingEnrollment {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "slot_id", nullable = false)
    private TrainingSlot slot;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "start_month", nullable = false, length = 7)
    private String startMonth;

    @Nullable
    @Column(name = "end_month", length = 7)
    private String endMonth;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    // Optional override of the first-month proration anchor, set by the organizer at first payment.
    // NULL = fall back to createdAt (the signup day). See TrainingBillingService#billableFromDay.
    @Nullable
    @Column(name = "billable_from")
    private LocalDate billableFrom;

    // The day the organizer removed this subscriber; NULL when they never did. Paid sessions from that day on
    // are owed back, whatever later happens to the sessions themselves. See TrainingRefundService#refundsToRevert.
    @Nullable
    @Column(name = "removed_from")
    private LocalDate removedFrom;

    @Column(name = "expiry_notified", nullable = false)
    private boolean expiryNotified = false;

    protected TrainingEnrollment() {}

    public TrainingEnrollment(TrainingSlot slot, User user, YearMonth startMonth, @Nullable YearMonth endMonth) {
        this.slot = slot;
        this.user = user;
        this.startMonth = startMonth.toString();
        this.endMonth = endMonth != null ? endMonth.toString() : null;
    }

    @PrePersist
    void onCreate() {
        this.createdAt = Instant.now();
    }

    /** Whether the subscription covers the given month. */
    public boolean covers(YearMonth month) {
        var m = month.toString();
        return startMonth.compareTo(m) <= 0 && (endMonth == null || endMonth.compareTo(m) >= 0);
    }

    /** Whether the organizer removed this subscriber on or before the given day. */
    public boolean isRemovedBy(LocalDate date) {
        return removedFrom != null && !removedFrom.isAfter(date);
    }

    public UUID getId() { return id; }
    public TrainingSlot getSlot() { return slot; }
    public User getUser() { return user; }
    public YearMonth getStartMonth() { return YearMonth.parse(startMonth); }
    @Nullable public YearMonth getEndMonth() { return endMonth != null ? YearMonth.parse(endMonth) : null; }
    public void setEndMonth(@Nullable YearMonth endMonth) { this.endMonth = endMonth != null ? endMonth.toString() : null; }
    public Instant getCreatedAt() { return createdAt; }
    @Nullable public LocalDate getBillableFrom() { return billableFrom; }
    public void setBillableFrom(@Nullable LocalDate billableFrom) { this.billableFrom = billableFrom; }
    @Nullable public LocalDate getRemovedFrom() { return removedFrom; }
    public void setRemovedFrom(@Nullable LocalDate removedFrom) { this.removedFrom = removedFrom; }
    public boolean isExpiryNotified() { return expiryNotified; }
    public void setExpiryNotified(boolean expiryNotified) { this.expiryNotified = expiryNotified; }
}
