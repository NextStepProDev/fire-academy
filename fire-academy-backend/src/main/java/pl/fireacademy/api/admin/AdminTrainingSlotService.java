package pl.fireacademy.api.admin;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.fireacademy.api.NotFoundException;
import pl.fireacademy.api.admin.TrainingSlotDtos.*;
import pl.fireacademy.domain.event.EventCategory;
import pl.fireacademy.domain.event.EventType;
import pl.fireacademy.domain.event.EventTypeRepository;
import pl.fireacademy.domain.instructor.Instructor;
import pl.fireacademy.domain.instructor.InstructorRepository;
import pl.fireacademy.domain.training.TrainingCancelledSession;
import pl.fireacademy.domain.training.TrainingCancelledSessionRepository;
import pl.fireacademy.domain.training.TrainingEnrollment;
import pl.fireacademy.domain.training.TrainingEnrollmentRepository;
import pl.fireacademy.domain.training.TrainingHolidayRepository;
import pl.fireacademy.domain.training.TrainingPaymentRepository;
import pl.fireacademy.domain.training.TrainingRefund;
import pl.fireacademy.domain.training.TrainingRefundService;
import pl.fireacademy.domain.training.TrainingSlot;
import pl.fireacademy.domain.training.TrainingSlotRepository;
import pl.fireacademy.infrastructure.i18n.MessageService;
import pl.fireacademy.infrastructure.mail.TrainingMailService;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class AdminTrainingSlotService {

    private static final java.time.format.DateTimeFormatter TIME_FMT =
            java.time.format.DateTimeFormatter.ofPattern("HH:mm");
    private static final String[] DAYS_PL = {
            "", "poniedziałek", "wtorek", "środa", "czwartek", "piątek", "sobota", "niedziela"
    };

    private final TrainingSlotRepository slotRepository;
    private final TrainingEnrollmentRepository enrollmentRepository;
    private final TrainingCancelledSessionRepository cancelledSessionRepository;
    private final TrainingPaymentRepository paymentRepository;
    private final TrainingHolidayRepository holidayRepository;
    private final TrainingRefundService refundService;
    private final EventTypeRepository eventTypeRepository;
    private final InstructorRepository instructorRepository;
    private final MessageService msg;
    private final TrainingMailService trainingMail;

    public AdminTrainingSlotService(TrainingSlotRepository slotRepository,
                                    TrainingEnrollmentRepository enrollmentRepository,
                                    TrainingCancelledSessionRepository cancelledSessionRepository,
                                    TrainingPaymentRepository paymentRepository,
                                    TrainingHolidayRepository holidayRepository,
                                    TrainingRefundService refundService,
                                    EventTypeRepository eventTypeRepository,
                                    InstructorRepository instructorRepository,
                                    MessageService msg,
                                    TrainingMailService trainingMail) {
        this.slotRepository = slotRepository;
        this.enrollmentRepository = enrollmentRepository;
        this.cancelledSessionRepository = cancelledSessionRepository;
        this.paymentRepository = paymentRepository;
        this.holidayRepository = holidayRepository;
        this.refundService = refundService;
        this.eventTypeRepository = eventTypeRepository;
        this.instructorRepository = instructorRepository;
        this.msg = msg;
        this.trainingMail = trainingMail;
    }

    @Transactional(readOnly = true)
    public List<TrainingSlotResponse> getAll(YearMonth month) {
        var slots = slotRepository.findAllActive();
        if (slots.isEmpty()) {
            return List.of();
        }
        // Counted for the whole list at once rather than one query per slot. A slot nobody covers is absent.
        var enrolled = new HashMap<UUID, Long>();
        for (Object[] row : enrollmentRepository.countCoveringBySlotIds(
                slots.stream().map(TrainingSlot::getId).toList(), month.toString())) {
            enrolled.put((UUID) row[0], (Long) row[1]);
        }
        return slots.stream()
                .map(s -> toResponse(s, enrolled.getOrDefault(s.getId(), 0L)))
                .toList();
    }

    @Transactional
    public TrainingSlotResponse create(CreateTrainingSlotRequest request) {
        var eventType = resolveTrainingType(request.eventTypeId());
        var slot = new TrainingSlot(eventType, request.dayOfWeek(), request.startTime(), request.maxParticipants());
        applyCommon(slot, request.instructorId(), request.startTime(), request.endTime(), request.price());
        return toResponse(slotRepository.save(slot), YearMonth.now().toString());
    }

    @Transactional
    public List<TrainingSlotResponse> createBatch(BatchCreateTrainingSlotRequest request) {
        var eventType = resolveTrainingType(request.eventTypeId());
        var instructor = resolveInstructor(request.instructorId());
        String month = YearMonth.now().toString();
        List<TrainingSlotResponse> created = new ArrayList<>();
        for (var row : request.slots()) {
            var slot = new TrainingSlot(eventType, row.dayOfWeek(), row.startTime(), row.maxParticipants());
            // The instructor is resolved once above rather than per row, which is why this does not
            // go through applyCommon — but the hours still go through the one method that checks them.
            slot.setInstructor(instructor);
            applySchedule(slot, row.startTime(), row.endTime(), row.price());
            created.add(toResponse(slotRepository.save(slot), month));
        }
        return created;
    }

    @Transactional
    public TrainingSlotResponse update(UUID id, UpdateTrainingSlotRequest request) {
        var slot = findOrThrow(id);

        // Snapshot of the values before the change (to detect differences for email D).
        var before = snapshot(slot);

        slot.setEventType(resolveTrainingType(request.eventTypeId()));
        slot.setDayOfWeek(request.dayOfWeek());
        slot.setMaxParticipants(request.maxParticipants());
        applyCommon(slot, request.instructorId(), request.startTime(), request.endTime(), request.price());
        var saved = slotRepository.save(slot);

        var changes = diff(before, snapshot(saved));
        if (!changes.isEmpty()) {
            var info = mailInfo(saved);
            var recipients = recipientsFrom(saved.getId(), YearMonth.now());
            if (!recipients.isEmpty()) {
                trainingMail.sendSlotModifications(recipients, info, changes);
            }
        }
        return toResponse(saved, YearMonth.now().toString());
    }

    @Transactional
    public TrainingSlotResponse toggleActive(UUID id) {
        var slot = findOrThrow(id);
        slot.setActive(!slot.isActive());
        return toResponse(slotRepository.save(slot), YearMonth.now().toString());
    }

    /**
     * Scheduled deactivation: the slot stops taking place from the given date. Sessions before it
     * happen normally. Notifies current subscribers by email (J) (indefinite +
     * those covering the month of the date). The date cannot be in the past.
     * <p>
     * A slot already deactivated can be given another date. Only the difference counts: a later date brings the
     * sessions in between back, an earlier one closes more of them. Whatever was closed before stays as it was —
     * registering it again would refund sessions that a month paid in the meantime never included.
     */
    @Transactional
    public TrainingSlotResponse deactivate(UUID id, java.time.LocalDate from) {
        var slot = findOrThrow(id);
        if (slot.isDeleted()) {
            throw new IllegalStateException(msg.get("trainingslot.not.found"));
        }
        if (from.isBefore(java.time.LocalDate.now())) {
            throw new IllegalArgumentException(msg.get("trainingslot.deactivate.past"));
        }
        var former = slot.getDeactivatedFrom();
        if (former != null && former.isBefore(from)) {
            requireDeactivationReversible(id, former, from);
            refundService.revokeForDeactivation(id, former, from);
        }
        slot.setDeactivatedFrom(from);
        var saved = slotRepository.save(slot);

        // Every session from `from` on no longer happens — register refunds for already-paid subscribers,
        // exactly as if each of those sessions were cancelled. Bounded to the booking horizon; unpaid
        // months are no-ops (a refund arises only for a session in a month the subscriber has paid).
        forEachSessionInWindow(from, saved.getDayOfWeek(), d -> {
            if (former == null || d.isBefore(former)) {
                refundService.registerForSlotSession(saved, d, TrainingRefund.TYPE_SESSION, null,
                        TrainingRefundService.ClosureCause.DEACTIVATION);
            }
        });

        var info = mailInfo(saved);
        var recipients = recipientsFrom(id, YearMonth.from(from));
        if (!recipients.isEmpty()) {
            trainingMail.sendSlotDeactivations(recipients, info, from);
        }
        return toResponse(saved, YearMonth.now().toString());
    }

    /** Undo deactivation — the slot becomes active again; drops the pending refunds the deactivation created (no email). */
    @Transactional
    public TrainingSlotResponse reactivate(UUID id) {
        var slot = findOrThrow(id);
        var former = slot.getDeactivatedFrom();
        slot.setDeactivatedFrom(null);
        slot.setActive(true);
        var saved = slotRepository.save(slot);
        if (former != null) {
            // Blocked if any deactivated session already had a cash refund / spent credit; otherwise revoke them.
            requireDeactivationReversible(id, former, null);
            refundService.revokeForDeactivation(id, former, null);
        }
        return toResponse(saved, YearMonth.now().toString());
    }

    /** Blocks bringing deactivated sessions back when their refunds can no longer be cleanly reversed. */
    private void requireDeactivationReversible(UUID slotId, java.time.LocalDate from,
                                               java.time.@Nullable LocalDate until) {
        switch (refundService.deactivationRestoreBlock(slotId, from, until)) {
            case CASH_PAID_OUT -> throw new IllegalStateException(msg.get("trainingrefund.restore.cash"));
            case CREDIT_SPENT -> throw new IllegalStateException(msg.get("trainingrefund.restore.credit.consumed"));
            case NONE -> { }
        }
    }

    /** Blocks a restore/reactivation when the refunds it would revive can no longer be cleanly reversed. */
    private void requireRefundsReversibleForSlotSession(UUID slotId, java.time.LocalDate date,
                                                        TrainingRefundService.ClosureCause undone) {
        if (refundService.hasCashRefundForSlotSession(slotId, date, undone)) {
            throw new IllegalStateException(msg.get("trainingrefund.restore.cash"));
        }
        if (refundService.hasConsumedCreditForSlotSession(slotId, date, undone)) {
            throw new IllegalStateException(msg.get("trainingrefund.restore.credit.consumed"));
        }
    }

    /**
     * Runs an action for every slot-weekday date from {@code from} up to the end of the booking horizon.
     * Shared by scheduled deactivation and permanent deletion — both of which stop upcoming sessions.
     */
    private void forEachSessionInWindow(java.time.LocalDate from, int dayOfWeek,
                                                    java.util.function.Consumer<java.time.LocalDate> action) {
        var horizon = YearMonth.now().plusMonths(2).atEndOfMonth();
        for (var d = from; !d.isAfter(horizon); d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() == dayOfWeek) {
                action.accept(d);
            }
        }
    }

    /**
     * Soft delete: the slot disappears from the catalog, but enrollments and contact data stay in the archive
     * (the admin can call former participants). Sends email E to current subscribers.
     */
    @Transactional
    public void delete(UUID id) {
        var slot = findOrThrow(id);
        if (slot.isDeleted()) {
            return;
        }
        // The slot stops taking place now: every upcoming session a subscriber has already paid for is money owed
        // back, exactly as a deactivation from today would be. Register those refunds BEFORE the soft-delete — the
        // covering-subscribers query and the live bill must still see the slot — otherwise a paid-ahead subscriber
        // is left with no service and no refund trace. DELETION is permanent (no restore), so no revoke path.
        forEachSessionInWindow(java.time.LocalDate.now(), slot.getDayOfWeek(),
                d -> refundService.registerForSlotSession(slot, d, TrainingRefund.TYPE_SESSION,
                        msg.get("trainingrefund.label.deletion"), TrainingRefundService.ClosureCause.DELETION));

        var info = mailInfo(slot);
        var recipients = recipientsFrom(id, YearMonth.now());
        if (!recipients.isEmpty()) {
            trainingMail.sendSlotDeletions(recipients, info);
        }
        slot.setDeletedAt(java.time.Instant.now());
        slotRepository.save(slot);
    }

    @Transactional(readOnly = true)
    public List<DeletedSlotResponse> getDeletedSlots() {
        var deleted = slotRepository.findDeleted();
        if (deleted.isEmpty()) {
            return List.of();
        }
        // Another archive that only grows — its members are fetched for every slot at once rather than
        // one query per slot.
        var participantsBySlot = new HashMap<UUID, List<ArchivedParticipant>>();
        var slotIds = deleted.stream().map(TrainingSlot::getId).toList();
        for (var te : enrollmentRepository.findAllForSlotsWithUser(slotIds)) {
            var u = te.getUser();
            participantsBySlot.computeIfAbsent(te.getSlot().getId(), k -> new ArrayList<>())
                    .add(new ArchivedParticipant(u.getFirstName(), u.getLastName(),
                            u.getEmail(), u.getPhone(), te.getStartMonth(), te.getEndMonth()));
        }
        return deleted.stream().map(s -> {
            var instr = s.getInstructor();
            var participants = participantsBySlot.getOrDefault(s.getId(), List.of());
            return new DeletedSlotResponse(
                    s.getId(), s.getEventType().getName(),
                    instr != null ? instr.getFirstName() + " " + instr.getLastName() : null,
                    s.getDayOfWeek(), s.getStartTime(), s.getEndTime(),
                    java.util.Objects.requireNonNull(s.getDeletedAt()), participants);
        }).toList();
    }

    // ── Cancelling individual sessions (email F) ─────────────────────────────

    @Transactional(readOnly = true)
    public List<CancelledSessionResponse> getCancelledSessions(UUID slotId) {
        return cancelledSessionRepository.findBySlotIdOrderBySessionDateAsc(slotId).stream()
                .map(cs -> new CancelledSessionResponse(cs.getId(), cs.getSessionDate()))
                .toList();
    }

    /**
     * Club-wide overview of cancelled sessions with the people each one affected (current subscribers of the
     * slot for that session's month). Used by the admin "Cancelled sessions" view — newest first, the frontend
     * splits it into upcoming (restorable) and archive by the {@code future} flag.
     */
    @Transactional(readOnly = true)
    public List<CancelledSessionOverviewItem> getCancelledOverview() {
        var today = java.time.LocalDate.now();
        var sessions = cancelledSessionRepository.findAllForOverview();
        if (sessions.isEmpty()) {
            return List.of();
        }
        // This list is an archive: it only ever grows, and it used to cost a handful of queries per row.
        // Subscribers, their payments and the unresolved refunds depend on (slot, month) or on nothing at
        // all, so they are fetched for the whole page up front.
        var subscribersBySlotMonth = subscribersFor(sessions);
        var paidIds = paidEnrollmentIdsFor(subscribersBySlotMonth);
        var owedBySession = refundService.pendingRefundEnrollmentIdsBySession();

        return sessions.stream().map(cs -> {
            var slot = cs.getSlot();
            var instr = slot.getInstructor();
            String month = YearMonth.from(cs.getSessionDate()).toString();
            var subscribers = subscribersBySlotMonth
                    .getOrDefault(new SlotMonth(slot.getId(), month), List.<TrainingEnrollment>of());
            // "Owed" follows the refund ledger, not just "paid the month": a refund still shows only while it is
            // unresolved. Once it is refunded / credited / made up, the badge clears (same truth as the Zwroty tab
            // and the client's panel). This also skips people who paid after the cancellation — their bill already
            // excluded the session, so nothing was ever owed to them.
            var owedIds = owedBySession.getOrDefault(
                    new TrainingRefundService.SessionKey(slot.getId(), cs.getSessionDate()), Set.<UUID>of());
            var participants = subscribers.stream().map(te -> {
                var u = te.getUser();
                boolean isPaid = paidIds.contains(te.getId());
                boolean owed = owedIds.contains(te.getId());
                return new AffectedParticipant(u.getFirstName(), u.getLastName(), u.getEmail(),
                        u.getPhone(), isPaid, owed);
            }).toList();
            var cause = TrainingRefundService.ClosureCause.SINGLE_SESSION;
            // Still one query per row (plus the credit balances behind it): deciding this needs the session's
            // own refund rows, and folding that into the batch above would mean reworking the refund engine.
            boolean restorable = refundService.isSessionRestorable(slot.getId(), cs.getSessionDate(), cause);
            return new CancelledSessionOverviewItem(
                    cs.getId(), slot.getId(), cs.getSessionDate(),
                    slot.getEventType().getName(),
                    instr != null ? instr.getFirstName() + " " + instr.getLastName() : null,
                    slot.getDayOfWeek(), slot.getStartTime(), slot.getEndTime(), slot.getPrice(),
                    !cs.getSessionDate().isBefore(today), restorable, participants);
        }).toList();
    }

    /** One slot in one billing month — what a page of cancelled sessions collapses down to. */
    private record SlotMonth(UUID slotId, String month) {
    }

    /**
     * Subscribers for every (slot, month) the given sessions touch, in one query per distinct month.
     * Sessions cluster into a handful of months, so this is a couple of queries for the whole page
     * instead of one per row.
     */
    private Map<SlotMonth, List<TrainingEnrollment>> subscribersFor(List<TrainingCancelledSession> sessions) {
        var slotsByMonth = new HashMap<String, Set<UUID>>();
        for (var cs : sessions) {
            slotsByMonth.computeIfAbsent(YearMonth.from(cs.getSessionDate()).toString(), k -> new HashSet<>())
                    .add(cs.getSlot().getId());
        }
        var bySlotMonth = new HashMap<SlotMonth, List<TrainingEnrollment>>();
        slotsByMonth.forEach((month, slotIds) -> {
            for (var te : enrollmentRepository.findCoveringForSlots(slotIds, month)) {
                bySlotMonth.computeIfAbsent(new SlotMonth(te.getSlot().getId(), month), k -> new ArrayList<>())
                        .add(te);
            }
        });
        return bySlotMonth;
    }

    /** Which of those subscriptions have the month paid — one query per distinct month. */
    private Set<UUID> paidEnrollmentIdsFor(Map<SlotMonth, List<TrainingEnrollment>> subscribers) {
        var idsByMonth = new HashMap<String, Set<UUID>>();
        subscribers.forEach((key, list) -> idsByMonth
                .computeIfAbsent(key.month(), k -> new HashSet<>())
                .addAll(list.stream().map(TrainingEnrollment::getId).toList()));
        var paid = new HashSet<UUID>();
        idsByMonth.forEach((month, ids) -> {
            if (!ids.isEmpty()) {
                paid.addAll(paymentRepository.findPaidEnrollmentIds(ids, month));
            }
        });
        return paid;
    }

    /** Cancels a specific session of a given slot (e.g. the instructor is ill) and notifies those enrolled for that month. */
    @Transactional
    public void cancelSession(UUID slotId, java.time.LocalDate date) {
        var slot = findOrThrow(slotId);
        if (slot.isDeleted()) {
            throw new IllegalStateException(msg.get("trainingslot.not.found"));
        }
        if (date.getDayOfWeek().getValue() != slot.getDayOfWeek()) {
            throw new IllegalArgumentException(msg.get("trainingsession.wrong.day"));
        }
        // Past dates are allowed on purpose: a session that already happened but did NOT take place must still
        // generate a refund for subscribers who paid that month (they paid while the price covered this session).
        if (cancelledSessionRepository.existsBySlotIdAndSessionDate(slotId, date)) {
            throw new IllegalStateException(msg.get("trainingsession.already.cancelled"));
        }
        // A whole-club day off or an effective deactivation already closed this date — the session does not
        // take place anyway, and cancelling it again would double-count it (emails, possible refunds).
        if (holidayRepository.existsByHolidayDate(date)
                || (slot.getDeactivatedFrom() != null && !slot.getDeactivatedFrom().isAfter(date))) {
            throw new IllegalStateException(msg.get("trainingsession.already.cancelled"));
        }

        cancelledSessionRepository.save(new TrainingCancelledSession(slot, date));
        notifyAndRefundForCancelledSession(slot, date);
    }

    /**
     * Cancels every session of one instructor on a given date (e.g. the instructor is unavailable), leaving
     * the rest of the schedule intact. Skips slots already cancelled for that date. Returns how many were cancelled.
     */
    @Transactional
    public int cancelInstructorDay(UUID instructorId, java.time.LocalDate date) {
        // Past dates allowed on purpose — a historical session that did not take place must still refund paid subscribers.
        var instructor = instructorRepository.findById(instructorId)
                .orElseThrow(() -> new NotFoundException(msg.get("instructor.not.found")));
        // A whole-club day off already cancels every session that date — nothing left to cancel per instructor.
        if (holidayRepository.existsByHolidayDate(date)) {
            throw new IllegalStateException(msg.get("traininginstructorday.holiday"));
        }
        String instructorName = instructor.getFirstName() + " " + instructor.getLastName();
        String month = YearMonth.from(date).toString();
        // A past day already happened — the "don't come" email is pointless retroactively; only refund.
        boolean notify = !date.isBefore(java.time.LocalDate.now());
        // Accumulate each affected PAID subscriber's cancelled sessions so they get ONE grouped email.
        var buckets = new java.util.LinkedHashMap<UUID, PersonCancellationBucket>();
        int cancelled = 0;
        for (var slot : slotRepository.findActiveByInstructorAndDayOfWeek(instructorId, date.getDayOfWeek().getValue())) {
            // Skip slots already deactivated by that date or already cancelled for it.
            if (slot.getDeactivatedFrom() != null && !slot.getDeactivatedFrom().isAfter(date)) {
                continue;
            }
            if (cancelledSessionRepository.existsBySlotIdAndSessionDate(slot.getId(), date)) {
                continue;
            }
            cancelledSessionRepository.save(new TrainingCancelledSession(slot, date));
            if (notify) {
                collectCancellations(buckets, slot, month);
            }
            refundService.registerForSlotSession(slot, date, TrainingRefund.TYPE_SESSION, null,
                    TrainingRefundService.ClosureCause.SINGLE_SESSION);
            cancelled++;
        }
        if (!buckets.isEmpty()) {   // filled only for a day that has not passed yet
            trainingMail.sendInstructorDayCancellations(
                    buckets.values().stream().map(PersonCancellationBucket::toMail).toList(), instructorName, date);
        }
        return cancelled;
    }

    /**
     * Adds a slot's subscribers to the per-person grouping for a grouped cancellation email.
     *
     * Everyone enrolled goes in, paid or not — the email's job is to stop people turning up. Only a paid
     * session carries a refund, so the price is attached for payers alone and the rest get the same email
     * without an amount.
     */
    private void collectCancellations(java.util.Map<UUID, PersonCancellationBucket> buckets, TrainingSlot slot, String month) {
        var subscribers = coveringSubscribers(slot, month);
        var paid = paidIdsOf(subscribers, month);
        for (var te : subscribers) {
            buckets.computeIfAbsent(te.getUser().getId(), k -> new PersonCancellationBucket(te.getUser()))
                    .add(slot.getEventType().getName(), slot.getStartTime(), slot.getEndTime(),
                            paid.contains(te.getId()) ? slot.getPrice() : null);
        }
    }

    /**
     * Registers refunds and emails the affected subscribers about a single cancelled session.
     *
     * EVERY subscriber covering that month is emailed, paid or not: the message exists to stop someone
     * travelling to a session that will not happen, and an unpaid subscriber intends to attend exactly as
     * much as a paid one. Only payers are told about a refund, and refunds themselves are registered for
     * payers alone — unchanged.
     */
    private void notifyAndRefundForCancelledSession(TrainingSlot slot, java.time.LocalDate date) {
        // A past session already happened — the cancellation email exists to tell people not to come, which is
        // pointless retroactively. Skip the email; still register the refund for paid subscribers.
        if (!date.isBefore(java.time.LocalDate.now())) {
            var info = mailInfo(slot);
            String month = YearMonth.from(date).toString();
            var subscribers = coveringSubscribers(slot, month);
            var paid = paidIdsOf(subscribers, month);
            if (!subscribers.isEmpty()) {
                trainingMail.sendSessionCancellations(subscribers.stream()
                        .map(te -> new TrainingMailService.SessionCancellation(te.getUser().getEmail(),
                                te.getUser().getFirstName(), paid.contains(te.getId()) ? slot.getPrice() : null))
                        .toList(), info, date);
            }
        }
        refundService.registerForSlotSession(slot, date, TrainingRefund.TYPE_SESSION, null,
                TrainingRefundService.ClosureCause.SINGLE_SESSION);
    }

    /** Everyone whose subscription covers the given month on this slot — paid or not. */
    private List<TrainingEnrollment> coveringSubscribers(TrainingSlot slot, String month) {
        return enrollmentRepository.findCoveringForSlot(slot.getId(), month);
    }

    /** Which of those subscriptions have the month paid — one query for the whole group, not one per person. */
    private java.util.Set<UUID> paidIdsOf(List<TrainingEnrollment> subscribers, String month) {
        var ids = subscribers.stream().map(TrainingEnrollment::getId).toList();
        if (ids.isEmpty()) {
            return java.util.Set.of();
        }
        return new HashSet<>(paymentRepository.findPaidEnrollmentIds(ids, month));
    }

    /**
     * Undo cancellation — the session will take place again; drops any pending refunds, which restores the
     * next-month cost for affected subscribers. Restricted to today-or-future sessions: a past session already
     * did not happen, and re-counting it would reopen a possibly settled month. No email is sent — the admin is
     * reminded (in the UI) to phone participants, since the cancellation email already went out.
     */
    @Transactional
    public void restoreSession(UUID slotId, java.time.LocalDate date) {
        if (date.isBefore(java.time.LocalDate.now())) {
            throw new IllegalArgumentException(msg.get("trainingsession.restore.past"));
        }
        // Cannot restore if the refund was already paid out in cash (or the credited surplus already spent).
        requireRefundsReversibleForSlotSession(slotId, date, TrainingRefundService.ClosureCause.SINGLE_SESSION);
        cancelledSessionRepository.deleteBySlotIdAndSessionDate(slotId, date);
        refundService.revokeForSlotSession(slotId, date, TrainingRefundService.ClosureCause.SINGLE_SESSION);
    }

    private record SlotSnapshot(String type, String instructor, String day, String time, String price) {}

    private SlotSnapshot snapshot(TrainingSlot s) {
        var instr = s.getInstructor();
        String time = s.getStartTime().format(TIME_FMT)
                + (s.getEndTime() != null ? "–" + s.getEndTime().format(TIME_FMT) : "");
        return new SlotSnapshot(
                s.getEventType().getName(),
                instr != null ? instr.getFirstName() + " " + instr.getLastName() : "—",
                DAYS_PL[s.getDayOfWeek()],
                time,
                s.getPrice() != null ? s.getPrice().toPlainString() + " zł" : "—");
    }

    private List<EventDtos.FieldChange> diff(SlotSnapshot a, SlotSnapshot b) {
        var changes = new ArrayList<EventDtos.FieldChange>();
        if (!a.type().equals(b.type())) changes.add(new EventDtos.FieldChange(msg.get("training.change.type"), a.type(), b.type()));
        if (!a.day().equals(b.day())) changes.add(new EventDtos.FieldChange(msg.get("training.change.day"), a.day(), b.day()));
        if (!a.time().equals(b.time())) changes.add(new EventDtos.FieldChange(msg.get("training.change.time"), a.time(), b.time()));
        if (!a.instructor().equals(b.instructor())) changes.add(new EventDtos.FieldChange(msg.get("training.change.instructor"), a.instructor(), b.instructor()));
        if (!a.price().equals(b.price())) changes.add(new EventDtos.FieldChange(msg.get("training.change.price"), a.price(), b.price()));
        return changes;
    }

    private TrainingMailService.SlotInfo mailInfo(TrainingSlot s) {
        var instr = s.getInstructor();
        return new TrainingMailService.SlotInfo(
                s.getEventType().getName(),
                instr != null ? instr.getFirstName() + " " + instr.getLastName() : null,
                s.getDayOfWeek(), s.getStartTime(), s.getEndTime(), s.getPrice());
    }

    /** Every subscriber of the slot from the given month on, as plain values that can leave the transaction. */
    private List<TrainingMailService.Recipient> recipientsFrom(UUID slotId, YearMonth month) {
        return enrollmentRepository.findActiveSubscribersForSlot(slotId, month.toString()).stream()
                .map(te -> new TrainingMailService.Recipient(te.getUser().getEmail(), te.getUser().getFirstName()))
                .toList();
    }

    private void applyCommon(TrainingSlot slot, @Nullable UUID instructorId, LocalTime startTime,
                             @Nullable LocalTime endTime, @Nullable BigDecimal price) {
        slot.setInstructor(resolveInstructor(instructorId));
        applySchedule(slot, startTime, endTime, price);
    }

    /**
     * The one place a slot's hours are set, and therefore the one place they are checked.
     * <p>
     * An end before the start is a slipped digit — 08:00 typed for 18:00 — and nothing downstream
     * would ever notice: the bill counts weekday occurrences times the price and never looks at the
     * hours. So the wrong time simply gets displayed, and not only in the panel. It goes out on the
     * public catalogue card, the roster, the group-session overlay on a client's calendar, and the
     * e-mails to everybody subscribed — enrolment confirmations, slot changes, cancellations. A
     * typo of the organizer's, delivered to their clients.
     * <p>
     * The rule already existed for the 1-on-1 plan ({@code PersonalTrainingService.validateTimes})
     * and not for group slots, which is the shape of omission that never reports itself: one of two
     * twin paths enforces something and the other does not.
     * <p>
     * Setting the hours and checking them in a single method is deliberate. Three call sites create
     * or reshape a slot, and a check any of them could forget to make is a check that will be
     * forgotten. A null end time stays legal — it always was, and it means "no end declared".
     */
    private void applySchedule(TrainingSlot slot, LocalTime startTime,
                               @Nullable LocalTime endTime, @Nullable BigDecimal price) {
        if (endTime != null && !endTime.isAfter(startTime)) {
            throw new IllegalArgumentException(msg.get("trainingslot.time.end.before.start"));
        }
        slot.setStartTime(startTime);
        slot.setEndTime(endTime);
        slot.setPrice(price);
    }

    private EventType resolveTrainingType(UUID eventTypeId) {
        var eventType = eventTypeRepository.findById(eventTypeId)
                .orElseThrow(() -> new NotFoundException(msg.get("eventtype.not.found")));
        if (eventType.getCategory() != EventCategory.TRAINING) {
            throw new IllegalArgumentException(msg.get("trainingslot.type.not.training"));
        }
        return eventType;
    }

    @Nullable
    private Instructor resolveInstructor(@Nullable UUID instructorId) {
        if (instructorId == null) {
            return null;
        }
        return instructorRepository.findById(instructorId)
                .orElseThrow(() -> new NotFoundException(msg.get("instructor.not.found")));
    }

    private TrainingSlot findOrThrow(UUID id) {
        return slotRepository.findById(id)
                .orElseThrow(() -> new NotFoundException(msg.get("trainingslot.not.found")));
    }

    private TrainingSlotResponse toResponse(TrainingSlot s, String month) {
        return toResponse(s, enrollmentRepository.countCovering(s.getId(), month));
    }

    private TrainingSlotResponse toResponse(TrainingSlot s, long enrolledThisMonth) {
        var et = s.getEventType();
        var instr = s.getInstructor();
        return new TrainingSlotResponse(
                s.getId(),
                et.getId(), et.getName(),
                instr != null ? instr.getId() : null,
                instr != null ? instr.getFirstName() + " " + instr.getLastName() : null,
                s.getDayOfWeek(), s.getStartTime(), s.getEndTime(), s.getPrice(),
                s.getMaxParticipants(),
                s.getDisplayOrder(),
                enrolledThisMonth,
                s.isActive(), s.getDeactivatedFrom(), isReactivatable(s), s.getCreatedAt()
        );
    }

    /** A deactivated slot can be reactivated only while every skipped session's refund is still reversible. */
    private boolean isReactivatable(TrainingSlot s) {
        var from = s.getDeactivatedFrom();
        return from == null || refundService.deactivationRestoreBlock(s.getId(), from, null)
                == TrainingRefundService.RestoreBlock.NONE;
    }
}
