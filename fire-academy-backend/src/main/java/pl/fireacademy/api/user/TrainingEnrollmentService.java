package pl.fireacademy.api.user;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.fireacademy.api.NotFoundException;
import pl.fireacademy.infrastructure.mail.TrainingMailService;
import pl.fireacademy.api.user.TrainingEnrollmentDtos.*;
import pl.fireacademy.domain.training.TrainingBillingService;
import pl.fireacademy.domain.training.TrainingCreditService;
import pl.fireacademy.domain.training.TrainingCancelledSessionRepository;
import pl.fireacademy.domain.training.TrainingEnrollment;
import pl.fireacademy.domain.training.TrainingEnrollmentRepository;
import pl.fireacademy.domain.training.TrainingHoliday;
import pl.fireacademy.domain.training.TrainingHolidayRepository;
import pl.fireacademy.domain.training.TrainingPaymentRepository;
import pl.fireacademy.domain.training.TrainingRefundRepository;
import pl.fireacademy.domain.training.TrainingSlot;
import pl.fireacademy.domain.training.TrainingSlotRepository;
import pl.fireacademy.domain.user.UserRepository;
import pl.fireacademy.infrastructure.i18n.MessageService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class TrainingEnrollmentService {

    /** How many months ahead (beyond the current one) can be booked. */
    private static final int BOOKABLE_MONTHS_AHEAD = 2;

    /**
     * How many days before the next month starts the user gets to see its estimated billing.
     * The current-month figure counts only the sessions still remaining, so near month-end it
     * drops toward zero — this preview surfaces what they'll actually owe for the coming month.
     */
    private static final int NEXT_MONTH_PREVIEW_DAYS = 7;

    private final TrainingEnrollmentRepository enrollmentRepository;
    private final TrainingSlotRepository slotRepository;
    private final TrainingCancelledSessionRepository cancelledSessionRepository;
    private final TrainingHolidayRepository holidayRepository;
    private final TrainingBillingService billing;
    private final TrainingCreditService creditService;
    private final TrainingPaymentRepository paymentRepository;
    private final TrainingRefundRepository refundRepository;
    private final UserRepository userRepository;
    private final MessageService msg;
    private final TrainingMailService trainingMail;
    private final EnrollmentQuota enrollmentQuota;

    public TrainingEnrollmentService(TrainingEnrollmentRepository enrollmentRepository,
                                     TrainingSlotRepository slotRepository,
                                     TrainingCancelledSessionRepository cancelledSessionRepository,
                                     TrainingHolidayRepository holidayRepository,
                                     TrainingBillingService billing,
                                     TrainingCreditService creditService,
                                     TrainingPaymentRepository paymentRepository,
                                     TrainingRefundRepository refundRepository,
                                     UserRepository userRepository,
                                     MessageService msg,
                                     TrainingMailService trainingMail,
                                     EnrollmentQuota enrollmentQuota) {
        this.enrollmentRepository = enrollmentRepository;
        this.slotRepository = slotRepository;
        this.cancelledSessionRepository = cancelledSessionRepository;
        this.holidayRepository = holidayRepository;
        this.billing = billing;
        this.creditService = creditService;
        this.paymentRepository = paymentRepository;
        this.refundRepository = refundRepository;
        this.userRepository = userRepository;
        this.msg = msg;
        this.trainingMail = trainingMail;
        this.enrollmentQuota = enrollmentQuota;
    }

    @Transactional
    public void enroll(UUID userId, UUID slotId, EnrollTrainingRequest request) {
        var current = YearMonth.now();
        var windowEnd = current.plusMonths(BOOKABLE_MONTHS_AHEAD);
        var start = request.startMonth();

        if (start.isBefore(current)) {
            throw new IllegalArgumentException(msg.get("trainingenrollment.month.past"));
        }
        if (start.isAfter(windowEnd)) {
            throw new IllegalArgumentException(msg.get("trainingenrollment.month.out.of.range"));
        }

        // The same two conditions as signing up for an event (UserEnrollmentService). The frontend already asks
        // for the missing data; this covers a request sent past it.
        var user = userRepository.findById(userId)
                .orElseThrow(() -> new NotFoundException(msg.get("error.user.not.found")));
        if (!user.hasPrivacyAccepted()) {
            throw new IllegalStateException(msg.get("trainingenrollment.privacy.required"));
        }
        if (user.getPhone() == null || user.getPhone().isBlank()) {
            throw new IllegalStateException(msg.get("trainingenrollment.phone.required"));
        }

        var slot = slotRepository.findByIdForUpdate(slotId)
                .orElseThrow(() -> new NotFoundException(msg.get("trainingslot.not.found")));
        if (!slot.isActive() || slot.isDeleted()) {
            throw new IllegalStateException(msg.get("trainingslot.inactive"));
        }
        // Already stopped, or scheduled to stop before the chosen month even starts (no sessions to attend).
        if (slot.getDeactivatedFrom() != null
                && (!slot.getDeactivatedFrom().isAfter(LocalDate.now())
                    || !slot.getDeactivatedFrom().isAfter(start.atDay(1)))) {
            throw new IllegalStateException(msg.get("trainingslot.inactive"));
        }

        var end = request.months() != null ? start.plusMonths(request.months() - 1L) : null;

        if (enrollmentRepository.existsOverlapping(userId, slotId, start.toString(),
                end != null ? end.toString() : null)) {
            throw new IllegalStateException(msg.get("trainingenrollment.duplicate"));
        }

        // Check spot availability for each covered month within the booking window.
        var lastToCheck = (end != null && end.isBefore(windowEnd)) ? end : windowEnd;
        for (var m = start; !m.isAfter(lastToCheck); m = m.plusMonths(1)) {
            if (enrollmentRepository.countCovering(slotId, m.toString()) >= slot.getMaxParticipants()) {
                throw new IllegalStateException(msg.get("trainingenrollment.full"));
            }
        }

        enrollmentQuota.claim(userId);
        var saved = enrollmentRepository.save(new TrainingEnrollment(slot, user, start, end));

        var info = slotInfo(slot);
        var billingMonth = start.isAfter(current) ? start : current;
        int sessions = billing.sessions(saved, billingMonth);
        BigDecimal amount = slot.getPrice() != null
                ? slot.getPrice().multiply(BigDecimal.valueOf(sessions)) : null;
        long taken = enrollmentRepository.countCovering(slotId, current.toString());
        trainingMail.sendEnrollmentConfirmation(user.getEmail(), user.getFirstName(), info,
                start, request.months(), billingMonth, sessions, amount);
        trainingMail.sendAdminEnrollmentNotification(true,
                user.getFirstName() + " " + user.getLastName(), user.getEmail(), info,
                periodLabel(start, end), taken, slot.getMaxParticipants());
    }

    @Transactional(readOnly = true)
    public List<MyTrainingEnrollmentResponse> getMyEnrollments(UUID userId) {
        var current = YearMonth.now();
        var enrollments = enrollmentRepository.findActiveByUser(userId, current.toString());
        if (enrollments.isEmpty()) {
            return List.of();
        }
        // Upcoming cancelled sessions and days off (from today to the end of the booking window).
        var slotIds = enrollments.stream().map(te -> te.getSlot().getId()).distinct().toList();
        var to = current.plusMonths(BOOKABLE_MONTHS_AHEAD).atEndOfMonth();
        var cancelledMap = cancelledSessionRepository
                .findForSlotsInRange(slotIds, LocalDate.now(), to).stream()
                .collect(Collectors.groupingBy(cs -> cs.getSlot().getId(),
                        Collectors.mapping(cs -> cs.getSessionDate(), Collectors.toList())));
        var holidays = holidayRepository.findByHolidayDateBetweenOrderByHolidayDateAsc(LocalDate.now(), to);

        // Days off and cancellations depend on the SLOT and the MONTH, never on the person, so they
        // are fetched once for the whole page — the same batching the organizer's roster and the
        // monthly payment overview already do. Per subscription this used to be two queries for the
        // billing month and two more for the next-month estimate; now it is two per distinct month
        // for the entire list. A subscription starting later than this one bills off its own start
        // month, hence a set of months rather than a single one.
        var slots = enrollments.stream().map(TrainingEnrollment::getSlot).toList();
        var months = new HashSet<YearMonth>();
        for (var te : enrollments) {
            var billingMonth = te.getStartMonth().isAfter(current) ? te.getStartMonth() : current;
            months.add(billingMonth);
            months.add(billingMonth.plusMonths(1));
        }
        var closedByMonth = new HashMap<YearMonth, Map<UUID, Set<LocalDate>>>();
        for (var m : months) {
            closedByMonth.put(m, billing.closedBySlotForMonth(slots, m));
        }

        return enrollments.stream()
                .map(te -> {
                    var slotHolidays = holidays.stream()
                            .map(TrainingHoliday::getHolidayDate)
                            .filter(d -> d.getDayOfWeek().getValue() == te.getSlot().getDayOfWeek())
                            .toList();
                    return toResponse(te, current, cancelledMap.getOrDefault(te.getSlot().getId(), List.of()),
                            slotHolidays, closedByMonth);
                })
                .toList();
    }

    @Transactional
    public void cancel(UUID userId, UUID enrollmentId) {
        // Locked, so a second click waits and then finds the subscription already ended or gone, and so a month
        // the organizer is marking as paid at this moment is seen by the paid-months check below.
        var te = enrollmentRepository.findByIdForUpdate(enrollmentId)
                .orElseThrow(() -> new NotFoundException(msg.get("trainingenrollment.not.found")));
        if (!te.getUser().getId().equals(userId)) {
            throw new NotFoundException(msg.get("trainingenrollment.not.found"));
        }
        var current = YearMonth.now();
        var endMonth = te.getEndMonth();
        // Cancelling may only ever shorten a subscription. Writing the current month over an end month
        // that has already passed would bring the subscription back to life, in a slot that may have
        // been full or closed since.
        if (endMonth != null && endMonth.isBefore(current)) {
            throw new IllegalStateException(msg.get("trainingenrollment.ended"));
        }
        // Already ends this month: nothing to change, so nobody gets another pair of mails either.
        if (current.equals(endMonth)) {
            return;
        }
        var slot = te.getSlot();
        var user = te.getUser();
        var info = slotInfo(slot);
        // Cancelling keeps only the current month — a month already paid beyond that would be orphaned
        // (money collected, no service, no refund trace). Settle it with the organizer first.
        boolean startsInFuture = te.getStartMonth().isAfter(current);
        for (var pm : paymentRepository.findPaidMonths(te.getId())) {
            if (startsInFuture || YearMonth.parse(pm).isAfter(current)) {
                throw new IllegalStateException(msg.get("trainingenrollment.cancel.paid.future"));
            }
        }
        YearMonth activeUntil;
        if (startsInFuture) {
            // A CREDITED refund's surplus would cascade-delete along with the enrollment, taking the money owed
            // with it — same guard as the admin's hard-delete path. An open refund needs no check of its own: it
            // exists only while its month is paid, and a paid month has been refused just above.
            if (creditService.availableBalance(te.getId()).signum() > 0) {
                throw new IllegalStateException(msg.get("trainingenrollment.cancel.credit"));
            }
            // Subscription has not started yet — remove it entirely.
            enrollmentRepository.delete(te);
            activeUntil = null;
        } else {
            // Cancellation from the next month — stays for the current one.
            // expiryNotified=true: the cancellation email (C) replaces the expiry email (K) from the scheduler.
            te.setEndMonth(current);
            te.setExpiryNotified(true);
            enrollmentRepository.save(te);
            activeUntil = current;
        }

        trainingMail.sendCancellationConfirmation(user.getEmail(), user.getFirstName(), info, activeUntil);
        trainingMail.sendAdminEnrollmentNotification(false,
                user.getFirstName() + " " + user.getLastName(), user.getEmail(), info,
                periodLabel(te.getStartMonth(), activeUntil),
                enrollmentRepository.countCovering(slot.getId(), current.toString()),
                slot.getMaxParticipants());
    }

    /**
     * Account deletion removes the user's training subscriptions (freeing their spots) — tell the organizer
     * which ones, exactly like a regular cancellation would. Call BEFORE the account is deleted. ALL of the
     * person's subscriptions are read, because an ended one, or one on a deleted slot, can still hold a refund or
     * a surplus. They are deleted here explicitly: they are managed in this persistence context, and leaving
     * them to the DB-level ON DELETE CASCADE would fail the flush (stale reference to the deleted user).
     * No-op without subscriptions.
     */
    @Transactional
    public void closeSubscriptionsBeforeAccountDeletion(UUID userId) {
        var current = YearMonth.now();
        var enrollments = enrollmentRepository.findAllByUserForUpdate(userId);
        if (enrollments.isEmpty()) {
            return;
        }
        var user = enrollments.getFirst().getUser();
        var unsettled = new ArrayList<TrainingMailService.UnsettledLine>();
        var owed = BigDecimal.ZERO;

        for (var te : enrollments) {
            var slot = te.getSlot();
            boolean active = !slot.isDeleted()
                    && (te.getEndMonth() == null || !te.getEndMonth().isBefore(current));
            if (active) {
                long takenAfter = Math.max(0,
                        enrollmentRepository.countCovering(slot.getId(), current.toString()) - 1);
                trainingMail.sendAdminEnrollmentNotification(false,
                        user.getFirstName() + " " + user.getLastName(), user.getEmail(), slotInfo(slot),
                        periodLabel(te.getStartMonth(), te.getEndMonth()), takenAfter, slot.getMaxParticipants());
            }
            // Read BEFORE the rows go: the payments and the refund ledger hang off the subscription
            // and cascade away with it.
            owed = owed.add(collectUnsettled(te, current, unsettled));
        }

        enrollmentRepository.deleteAll(enrollments);

        if (!unsettled.isEmpty()) {
            trainingMail.sendAdminAccountDeletionUnsettled(
                    user.getFirstName() + " " + user.getLastName(), user.getEmail(), unsettled, owed);
        }
    }

    /**
     * What this subscription takes with it when the account goes: months already paid for that will
     * not be attended, refunds the organizer has not settled yet, and any surplus credit nobody spent.
     * <p>
     * {@code cancel} above refuses to leave exactly this behind — "money collected, no service, no
     * refund trace" — and the organizer's own removal registers proper refunds for it. Deleting an
     * account can do neither: the account has to go, and the refund rows would go with it. So the
     * obligation is reported instead of recorded, in a mail that reaches the organizer only.
     * <p>
     * Months before the current one are attended and settled; they are not listed. Neither are the months of a
     * subscription that already stopped (the organizer removed the person, or deleted the slot): there every
     * paid session nobody will attend has a refund of its own, and listing the month would count it twice. For
     * the same reason a listed month is reduced by the refunds already registered in it.
     *
     * @return the total added to {@code into}, so the caller can sum across subscriptions
     */
    private BigDecimal collectUnsettled(TrainingEnrollment te, YearMonth current,
                                        List<TrainingMailService.UnsettledLine> into) {
        String trainingName = te.getSlot().getEventType().getName();
        var sum = BigDecimal.ZERO;

        boolean stopped = te.getRemovedFrom() != null || te.getSlot().isDeleted();
        for (String paidMonth : stopped ? List.<String>of() : paymentRepository.findPaidMonths(te.getId())) {
            var month = YearMonth.parse(paidMonth);
            if (month.isBefore(current)) {
                continue;
            }
            // The frozen value is what was actually collected; the live bill is the only figure
            // available for rows predating V26, which never stored one. Read as a value, not as an
            // entity: the subscription is about to be deleted, and a TrainingPayment sitting in the
            // persistence context would still reference it at the next flush.
            var collected = paymentRepository.findCollectedValue(te.getId(), paidMonth)
                    .orElseGet(() -> billing.amount(te, month));
            if (collected == null) {
                continue;
            }
            var amount = collected.subtract(refundRepository.sumForEnrollmentAndMonth(te.getId(), paidMonth));
            if (amount.signum() <= 0) {
                continue;
            }
            into.add(new TrainingMailService.UnsettledLine(trainingName,
                    msg.get("email.training.admin.unsettled.month"),
                    TrainingMailService.monthLabel(month), amount));
            sum = sum.add(amount);
        }

        var pending = refundRepository.sumPendingForEnrollment(te.getId());
        if (pending.signum() > 0) {
            into.add(new TrainingMailService.UnsettledLine(trainingName,
                    msg.get("email.training.admin.unsettled.refund"), "", pending));
            sum = sum.add(pending);
        }

        var credit = creditService.availableBalance(te.getId());
        if (credit.signum() > 0) {
            into.add(new TrainingMailService.UnsettledLine(trainingName,
                    msg.get("email.training.admin.unsettled.credit"), "", credit));
            sum = sum.add(credit);
        }
        return sum;
    }

    private TrainingMailService.SlotInfo slotInfo(TrainingSlot slot) {
        var instr = slot.getInstructor();
        return new TrainingMailService.SlotInfo(
                slot.getEventType().getName(),
                instr != null ? instr.getFirstName() + " " + instr.getLastName() : null,
                slot.getDayOfWeek(), slot.getStartTime(), slot.getEndTime(), slot.getPrice());
    }

    /**
     * The slot's closed dates for a month out of the page-wide prefetch. Empty when the month was
     * never asked for — which cannot happen for the two months a row actually bills, and is the
     * right answer (nothing closed) rather than a crash if a third one is ever added.
     */
    private static Set<LocalDate> closedFor(Map<YearMonth, Map<UUID, Set<LocalDate>>> closedByMonth,
                                            YearMonth month, UUID slotId) {
        return closedByMonth.getOrDefault(month, Map.of()).getOrDefault(slotId, Set.of());
    }

    private String periodLabel(YearMonth start, @Nullable YearMonth end) {
        String startLbl = TrainingMailService.monthLabel(start);
        return end != null ? startLbl + " – " + TrainingMailService.monthLabel(end)
                : msg.get("email.training.details.duration.indefinite");
    }

    private MyTrainingEnrollmentResponse toResponse(TrainingEnrollment te, YearMonth current,
                                                    List<LocalDate> cancelledDates, List<LocalDate> holidayDates,
                                                    Map<YearMonth, Map<UUID, Set<LocalDate>>> closedByMonth) {
        TrainingSlot slot = te.getSlot();
        var et = slot.getEventType();
        var instr = slot.getInstructor();
        var start = te.getStartMonth();
        var billingMonth = start.isAfter(current) ? start : current;
        var closed = closedFor(closedByMonth, billingMonth, slot.getId());
        int sessions = billing.sessions(te, billingMonth, closed);
        // The surplus balance and the month's payment row are each read ONCE and then handed to
        // everything below that needs them. Both used to be fetched again inside creditService's
        // convenience methods, which is how one line of a bill came to cost nine queries.
        BigDecimal creditBalance = creditService.availableBalance(te.getId());
        var billingPayment = paymentRepository
                .findByEnrollmentIdAndYearMonth(te.getId(), billingMonth.toString());
        boolean billingMonthPaid = billingPayment.isPresent();
        // Surplus credit (from CREDITED refunds) discounts the bill; monthlyAmount is the NET the user pays.
        // A paid month uses the amount frozen on its payment row, an unpaid one the live figure —
        // the same branch creditService.appliedFor makes, on rows we already hold.
        BigDecimal monthlyCredit = billingMonthPaid
                ? billingPayment.get().getCreditApplied()
                : creditService.liveAppliedFor(te, billingMonth, creditBalance);
        BigDecimal monthlyAmount = slot.getPrice() != null
                ? slot.getPrice().multiply(BigDecimal.valueOf(sessions)).subtract(monthlyCredit).max(BigDecimal.ZERO)
                : null;
        // Money owed for cancelled paid sessions not yet resolved by the organizer.
        BigDecimal pendingRefundAmount = refundRepository.sumPendingForEnrollment(te.getId());
        // What the client actually paid for the billing month — the amount frozen on the payment row. Legacy
        // rows without it fall back to the live bill + this month's still-unresolved refunds (so a paid month
        // later cut by a cancellation/deactivation shows the real amount, not the recomputed 0).
        BigDecimal billingMonthPaidAmount = null;
        if (billingMonthPaid) {
            var stored = billingPayment.get().getAmount();
            billingMonthPaidAmount = stored != null ? stored : (monthlyAmount != null
                    ? monthlyAmount.add(refundRepository.sumPendingForEnrollmentAndMonth(te.getId(), billingMonth.toString()))
                    : null);
        }
        // Surplus still waiting for upcoming months = total available minus the part already shown on the
        // (unpaid) current bill; when the current month is paid, nothing was applied to it, so it's the full balance.
        BigDecimal upcomingCreditBalance = creditBalance
                .subtract(billingMonthPaid ? BigDecimal.ZERO : monthlyCredit).max(BigDecimal.ZERO);

        // Next-month estimate: only once we are within the preview window before it starts and the
        // subscription is still active that month (open-ended or ending no earlier than then).
        YearMonth nextMonth = billingMonth.plusMonths(1);
        YearMonth nextBillingMonth = null;
        Integer nextMonthSessions = null;
        BigDecimal nextMonthAmount = null;
        BigDecimal nextMonthCredit = null;
        boolean inPreviewWindow = !LocalDate.now().isBefore(nextMonth.atDay(1).minusDays(NEXT_MONTH_PREVIEW_DAYS));
        boolean activeNextMonth = te.getEndMonth() == null || !te.getEndMonth().isBefore(nextMonth);
        if (inPreviewWindow && activeNextMonth) {
            nextBillingMonth = nextMonth;
            nextMonthSessions = billing.sessions(te, nextMonth, closedFor(closedByMonth, nextMonth, slot.getId()));
            nextMonthCredit = creditService.appliedFor(te, nextMonth, creditBalance);
            nextMonthAmount = slot.getPrice() != null
                    ? slot.getPrice().multiply(BigDecimal.valueOf(nextMonthSessions)).subtract(nextMonthCredit).max(BigDecimal.ZERO)
                    : null;
        }

        return new MyTrainingEnrollmentResponse(
                te.getId(), slot.getId(), et.getId(), et.getName(),
                instr != null ? instr.getFirstName() + " " + instr.getLastName() : null,
                slot.getDayOfWeek(), slot.getStartTime(), slot.getEndTime(), slot.getPrice(),
                start, te.getEndMonth(), billingMonth, sessions, monthlyAmount, monthlyCredit, billingMonthPaid,
                billingMonthPaidAmount, pendingRefundAmount, upcomingCreditBalance, nextBillingMonth, nextMonthSessions,
                nextMonthAmount, nextMonthCredit, cancelledDates, holidayDates, slot.getDeactivatedFrom()
        );
    }

    /**
     * Number of sessions on a given weekday (ISO 1–7) to be paid for in the month, ignoring days off and
     * cancellations. Kept for the pure-counting unit tests; production billing uses {@link TrainingBillingService}.
     */
    public static int sessionsInMonth(int isoDayOfWeek, YearMonth month) {
        return TrainingBillingService.sessionsInMonth(isoDayOfWeek, month, Set.of());
    }
}
