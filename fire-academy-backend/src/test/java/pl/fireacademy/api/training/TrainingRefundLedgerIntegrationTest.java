package pl.fireacademy.api.training;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.transaction.support.TransactionTemplate;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.api.admin.AdminTrainingRefundService;
import pl.fireacademy.api.user.TrainingEnrollmentService;
import pl.fireacademy.domain.event.EventCategory;
import pl.fireacademy.domain.event.EventType;
import pl.fireacademy.domain.event.EventTypeRepository;
import pl.fireacademy.domain.training.TrainingEnrollment;
import pl.fireacademy.domain.training.TrainingEnrollmentRepository;
import pl.fireacademy.domain.training.TrainingPayment;
import pl.fireacademy.domain.training.TrainingPaymentRepository;
import pl.fireacademy.domain.training.TrainingRefund;
import pl.fireacademy.domain.training.TrainingRefundRepository;
import pl.fireacademy.domain.training.TrainingSlot;
import pl.fireacademy.domain.training.TrainingSlotRepository;
import pl.fireacademy.infrastructure.mail.TrainingMailService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Money the club owes a subscriber may leave the ledger only when the organizer settles it. Every test here
 * is a way it used to disappear, or to be counted short, as a side effect of something else.
 */
class TrainingRefundLedgerIntegrationTest extends BaseIntegrationTest {

    private static final YearMonth NEXT = YearMonth.now().plusMonths(1);
    private static final int MONDAY = 1;
    private static final BigDecimal PRICE = BigDecimal.valueOf(90);

    @Autowired private EventTypeRepository eventTypeRepository;
    @Autowired private TrainingSlotRepository slotRepository;
    @Autowired private TrainingEnrollmentRepository enrollmentRepository;
    @Autowired private TrainingPaymentRepository paymentRepository;
    @Autowired private TrainingRefundRepository refundRepository;
    @Autowired private AdminTrainingRefundService refundService;
    @Autowired private TrainingEnrollmentService userEnrollmentService;
    @Autowired private TransactionTemplate transaction;

    @MockitoBean private TrainingMailService trainingMail;

    private String admin;
    private TrainingSlot slot;

    @BeforeEach
    void seed() {
        admin = adminToken();
        userToken();
        EventType type = new EventType(EventCategory.TRAINING, "Boks");
        type.setActive(true);
        type.setDisplayOrder(0);
        slot = new TrainingSlot(eventTypeRepository.save(type), MONDAY, LocalTime.of(18, 0), 8);
        slot.setPrice(PRICE);
        slot.setActive(true);
        slot = slotRepository.save(slot);
    }

    /** Subscribed from next month, so that every session of the paid month is still ahead whatever day it is. */
    private TrainingEnrollment subscribe() {
        var user = userRepository.findById(regularUserId()).orElseThrow();
        return enrollmentRepository.save(new TrainingEnrollment(slot, user, NEXT, null));
    }

    private void pay(TrainingEnrollment te, long cash, long credit) {
        paymentRepository.save(new TrainingPayment(te, NEXT, BigDecimal.valueOf(credit), BigDecimal.valueOf(cash), true));
    }

    private static List<LocalDate> mondays(YearMonth month) {
        return month.atDay(1).datesUntil(month.plusMonths(1).atDay(1))
                .filter(d -> d.getDayOfWeek().getValue() == MONDAY).toList();
    }

    private static long fullMonth() {
        return mondays(NEXT).size() * 90L;
    }

    private void cancelSession(LocalDate date) throws Exception {
        mockMvc.perform(post("/api/admin/training-slots/" + slot.getId() + "/cancel-session")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sessionDate\":\"" + date + "\"}"))
            .andExpect(status().isCreated());
    }

    private UUID addDayOff(LocalDate date) throws Exception {
        String json = mockMvc.perform(post("/api/admin/training-holidays")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"date\":\"" + date + "\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        return UUID.fromString(com.jayway.jsonpath.JsonPath.read(json, "$.id"));
    }

    private void removeDayOff(UUID id) throws Exception {
        mockMvc.perform(delete("/api/admin/training-holidays/" + id).header("Authorization", "Bearer " + admin))
            .andExpect(status().isNoContent());
    }

    private void removeSubscriber(UUID enrollmentId, ResultMatcher expected) throws Exception {
        mockMvc.perform(delete("/api/admin/training-enrollments/" + enrollmentId)
                .param("date", LocalDate.now().toString())
                .header("Authorization", "Bearer " + admin))
            .andExpect(expected);
    }

    /** What the organizer's endpoint does, without its rule that nobody is removed before the start month. */
    private void markRemoved(UUID enrollmentId, LocalDate from) {
        transaction.executeWithoutResult(s ->
                enrollmentRepository.findById(enrollmentId).orElseThrow().setRemovedFrom(from));
    }

    private List<TrainingRefund> refunds() {
        return refundRepository.findAll();
    }

    /** Subscribed since this month, with next month paid: the shape in which the organizer can remove today. */
    private TrainingEnrollment subscribeFromThisMonth() {
        var user = userRepository.findById(regularUserId()).orElseThrow();
        return enrollmentRepository.save(new TrainingEnrollment(slot, user, YearMonth.now(), null));
    }

    @Test
    void shouldKeepAnOpenRefundWhenRemovalFindsNothingElseToRefund() throws Exception {
        var te = subscribeFromThisMonth();
        // Only one session was paid for, and that very session is the one called off.
        paymentRepository.save(new TrainingPayment(te, NEXT, BigDecimal.ZERO, PRICE, true));
        cancelSession(mondays(NEXT).getFirst());
        assertEquals(1, refunds().size());

        removeSubscriber(te.getId(), status().isNoContent());

        assertEquals(1, refunds().size(), "zwrot za odwołane zajęcia nadal się należy");
        assertTrue(enrollmentRepository.findById(te.getId()).isPresent());
        assertTrue(paymentRepository.findByEnrollmentIdAndYearMonth(te.getId(), NEXT.toString()).isPresent());
    }

    @Test
    void shouldNotEraseRefundsWhenTheSameRemovalIsSentTwice() throws Exception {
        var te = subscribeFromThisMonth();
        pay(te, fullMonth(), 0);

        removeSubscriber(te.getId(), status().isNoContent());
        int owed = refunds().size();
        assertEquals(mondays(NEXT).size(), owed);
        removeSubscriber(te.getId(), status().isConflict());

        assertEquals(owed, refunds().size());
    }

    @Test
    void shouldStillDeleteWithoutATraceWhenNothingWasEverOwed() throws Exception {
        var te = subscribeFromThisMonth();

        removeSubscriber(te.getId(), status().isNoContent());

        assertTrue(enrollmentRepository.findById(te.getId()).isEmpty());
    }

    @Test
    void shouldNotReviveASubscriptionThatEndedEarlier() throws Exception {
        var user = userRepository.findById(regularUserId()).orElseThrow();
        var ended = YearMonth.now().minusMonths(2);
        var te = enrollmentRepository.save(new TrainingEnrollment(slot, user, ended, ended));
        refundRepository.save(new TrainingRefund(te, mondays(ended).getFirst(), PRICE, TrainingRefund.TYPE_SESSION, null));

        removeSubscriber(te.getId(), status().isNoContent());

        assertEquals(ended, enrollmentRepository.findById(te.getId()).orElseThrow().getEndMonth());
    }

    @Test
    void shouldRefundSessionsPaidWithSurplusOnRemoval() throws Exception {
        var te = subscribeFromThisMonth();
        pay(te, 0, fullMonth());   // the whole month covered by an earlier overpayment

        removeSubscriber(te.getId(), status().isNoContent());

        assertEquals(mondays(NEXT).size(), refunds().size());
        assertTrue(enrollmentRepository.findById(te.getId()).isPresent());
    }

    @Test
    void shouldRefundACancelledSessionPaidWithSurplus() throws Exception {
        var te = subscribe();
        pay(te, 0, fullMonth());

        cancelSession(mondays(NEXT).getFirst());

        assertEquals(1, refunds().size());
    }

    @Test
    void shouldKeepTheRefundOfARemovedSubscriberWhenADayOffIsUndone() throws Exception {
        var date = mondays(NEXT).getFirst();
        var te = subscribe();
        pay(te, fullMonth(), 0);
        refundRepository.save(new TrainingRefund(te, date, PRICE, TrainingRefund.TYPE_SESSION, "Wypisanie uczestnika"));
        markRemoved(te.getId(), date);

        removeDayOff(addDayOff(date));

        assertEquals(1, refunds().size(), "zajęcia wracają, ale ta osoba już na nich nie będzie");
    }

    @Test
    void shouldStillDropTheRefundOfSomebodyRemovedOnlyLater() throws Exception {
        var date = mondays(NEXT).getFirst();
        var te = subscribe();
        pay(te, fullMonth(), 0);
        UUID dayOff = addDayOff(date);
        assertEquals(1, refunds().size());
        markRemoved(te.getId(), date.plusDays(1));

        removeDayOff(dayOff);

        assertEquals(0, refunds().size(), "te zajęcia wracają przed dniem wypisania");
    }

    @Test
    void shouldKeepRefundsOfADeletedSlotWhenADayOffIsUndone() throws Exception {
        var te = subscribe();
        pay(te, fullMonth(), 0);
        UUID dayOff = addDayOff(mondays(NEXT).getFirst());

        mockMvc.perform(delete("/api/admin/training-slots/" + slot.getId()).header("Authorization", "Bearer " + admin))
            .andExpect(status().isNoContent());
        assertEquals(mondays(NEXT).size(), refunds().size());
        removeDayOff(dayOff);

        assertEquals(mondays(NEXT).size(), refunds().size(), "termin skasowany na stałe, zajęcia nie wracają");
    }

    @Test
    void shouldReportOpenRefundsOfEndedAndDeletedTrainingsWhenAnAccountGoes() throws Exception {
        var te = subscribe();
        pay(te, fullMonth(), 0);
        mockMvc.perform(delete("/api/admin/training-slots/" + slot.getId()).header("Authorization", "Bearer " + admin))
            .andExpect(status().isNoContent());

        deleteAccount();

        assertEquals(0, BigDecimal.valueOf(fullMonth()).compareTo(reportedTotal()));
        assertEquals(0, enrollmentRepository.count());
    }

    @Test
    void shouldReportAPaidMonthAndItsOpenRefundOnlyOnce() throws Exception {
        var te = subscribe();
        pay(te, fullMonth(), 0);
        cancelSession(mondays(NEXT).getFirst());

        deleteAccount();

        assertEquals(0, BigDecimal.valueOf(fullMonth()).compareTo(reportedTotal()),
                "miesiąc bez odwołanych zajęć + zwrot za nie = dokładnie to, co wpłacono");
    }

    private void deactivate(LocalDate from, ResultMatcher expected) throws Exception {
        mockMvc.perform(post("/api/admin/training-slots/" + slot.getId() + "/deactivate")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"from\":\"" + from + "\"}"))
            .andExpect(expected);
    }

    private void reactivate(ResultMatcher expected) throws Exception {
        mockMvc.perform(post("/api/admin/training-slots/" + slot.getId() + "/reactivate")
                .header("Authorization", "Bearer " + admin))
            .andExpect(expected);
    }

    private void changeWeekday(int dayOfWeek) {
        transaction.executeWithoutResult(s ->
                slotRepository.findById(slot.getId()).orElseThrow().setDayOfWeek(dayOfWeek));
    }

    private void settle(LocalDate date, String type) {
        refundService.settle(refunds().stream().filter(r -> r.getSessionDate().equals(date)).findFirst()
                .orElseThrow().getId(), type);
    }

    private List<LocalDate> refundDates() {
        return refunds().stream().map(TrainingRefund::getSessionDate).sorted().toList();
    }

    @Test
    void shouldDropRefundsOfSessionsThatComeBackWhenADeactivationIsPostponed() throws Exception {
        pay(subscribe(), fullMonth(), 0);
        var mondays = mondays(NEXT);
        deactivate(mondays.getFirst(), status().isOk());
        assertEquals(mondays, refundDates());

        deactivate(mondays.get(2), status().isOk());

        assertEquals(mondays.subList(2, mondays.size()), refundDates());
    }

    @Test
    void shouldKeepTheRefundOfASessionCancelledOnItsOwnWhenADeactivationIsPostponed() throws Exception {
        pay(subscribe(), fullMonth(), 0);
        var mondays = mondays(NEXT);
        cancelSession(mondays.get(1));
        deactivate(mondays.getFirst(), status().isOk());
        assertEquals(mondays, refundDates());

        deactivate(mondays.get(3), status().isOk());

        var stillOff = new java.util.ArrayList<>(List.of(mondays.get(1)));
        stillOff.addAll(mondays.subList(3, mondays.size()));
        assertEquals(stillOff, refundDates());
    }

    @Test
    void shouldRefusePostponingOnlyWhenCashWasPaidForASessionThatComesBack() throws Exception {
        pay(subscribe(), fullMonth(), 0);
        var mondays = mondays(NEXT);
        deactivate(mondays.getFirst(), status().isOk());
        settle(mondays.get(1), TrainingRefund.SETTLEMENT_REFUNDED);

        deactivate(mondays.get(2), status().isConflict());
        assertEquals(mondays, refundDates(), "odmowa niczego nie zmienia");

        deactivate(mondays.get(1), status().isOk());
        assertEquals(mondays.subList(1, mondays.size()), refundDates());
    }

    @Test
    void shouldDropDeactivationRefundsAlsoAfterTheWeekdayChanged() throws Exception {
        pay(subscribe(), fullMonth(), 0);
        deactivate(mondays(NEXT).getFirst(), status().isOk());
        changeWeekday(3);

        reactivate(status().isOk());

        assertEquals(List.of(), refundDates());
    }

    @Test
    void shouldRefuseReactivationAfterAWeekdayChangeWhenCashWasPaid() throws Exception {
        pay(subscribe(), fullMonth(), 0);
        deactivate(mondays(NEXT).getFirst(), status().isOk());
        settle(mondays(NEXT).getFirst(), TrainingRefund.SETTLEMENT_REFUNDED);
        changeWeekday(3);

        mockMvc.perform(get("/api/admin/training-slots").header("Authorization", "Bearer " + admin))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                    .jsonPath("$[0].reactivatable").value(false));
        reactivate(status().isConflict());

        assertEquals(mondays(NEXT), refundDates());
    }

    @Test
    void shouldNotRefundAMonthPaidAfterItsSessionsWereAlreadyOff() throws Exception {
        var mondays = mondays(NEXT);
        var te = subscribe();
        deactivate(mondays.get(2), status().isOk());
        pay(te, 2 * 90L, 0);   // the bill already left out everything from the third Monday on

        deactivate(mondays.get(2), status().isOk());

        assertEquals(List.of(), refundDates());
    }

    @Test
    void shouldRefundOnlyTheNewlyClosedSessionsWhenADeactivationIsBroughtForward() throws Exception {
        var mondays = mondays(NEXT);
        var te = subscribe();
        deactivate(mondays.get(2), status().isOk());
        pay(te, 2 * 90L, 0);

        deactivate(mondays.get(1), status().isOk());

        assertEquals(List.of(mondays.get(1)), refundDates());
    }

    @Test
    void shouldKeepRefundsOfSessionsAlreadyMissedWhenTheTrainingComesBack() throws Exception {
        var te = subscribeFromThisMonth();
        var missed = LocalDate.now().with(java.time.temporal.TemporalAdjusters.previous(java.time.DayOfWeek.MONDAY));
        refundRepository.save(new TrainingRefund(te, missed, PRICE, TrainingRefund.TYPE_SESSION, null));
        refundRepository.save(new TrainingRefund(te, LocalDate.now(), PRICE, TrainingRefund.TYPE_SESSION, null));
        refundRepository.save(new TrainingRefund(te, mondays(NEXT).getFirst(), PRICE, TrainingRefund.TYPE_SESSION, null));
        transaction.executeWithoutResult(s ->
                slotRepository.findById(slot.getId()).orElseThrow().setDeactivatedFrom(missed));

        reactivate(status().isOk());

        assertEquals(List.of(missed), refundDates(), "te zajęcia już przepadły, reaktywacja ich nie odda");
    }

    @Test
    void shouldRefuseReactivationWhenOnlyPartOfTheSurplusIsLeft() throws Exception {
        var te = subscribe();
        pay(te, fullMonth(), 0);
        var mondays = mondays(NEXT);
        deactivate(mondays.get(mondays.size() - 2), status().isOk());
        for (var date : refundDates()) {
            settle(date, TrainingRefund.SETTLEMENT_CREDITED);
        }
        // Half of the 180 zl went into another month: each session alone still looks covered, together they are not.
        paymentRepository.save(new TrainingPayment(te, NEXT.plusMonths(1), PRICE, BigDecimal.ZERO, true));

        reactivate(status().isConflict());

        assertEquals(2, refunds().size());
    }

    private void deleteAccount() throws Exception {
        mockMvc.perform(delete("/api/admin/users/" + regularUserId()).header("Authorization", "Bearer " + admin))
            .andExpect(status().is2xxSuccessful());
    }

    private BigDecimal reportedTotal() {
        var total = ArgumentCaptor.forClass(BigDecimal.class);
        verify(trainingMail).sendAdminAccountDeletionUnsettled(anyString(), anyString(), any(), total.capture());
        return total.getValue();
    }

    @Test
    void shouldLetOnlyOneOfTwoSimultaneousSettlementsThrough() throws Exception {
        var te = subscribe();
        var refund = refundRepository.save(new TrainingRefund(te, mondays(NEXT).getFirst(), PRICE,
                TrainingRefund.TYPE_SESSION, null));

        int settled = raceWhileLocked(te.getId(),
                () -> { refundService.settle(refund.getId(), TrainingRefund.SETTLEMENT_REFUNDED); return null; },
                () -> { refundService.settle(refund.getId(), TrainingRefund.SETTLEMENT_CREDITED); return null; });

        assertEquals(1, settled, "jeden zwrot rozlicza się raz: albo gotówką, albo nadpłatą");
    }

    @Test
    void shouldMailOnceWhenTheSameCancellationArrivesTwice() throws Exception {
        var te = subscribeFromThisMonth();
        var userId = regularUserId();
        Callable<Void> cancel = () -> { userEnrollmentService.cancel(userId, te.getId()); return null; };

        assertEquals(2, raceWhileLocked(te.getId(), cancel, cancel), "drugie kliknięcie nie jest błędem");

        verify(trainingMail, times(1)).sendCancellationConfirmation(any(), any(), any(), any());
    }

    /**
     * Starts both while the subscription row is held, so they are certain to overlap: without the lock each reads
     * the same state at once and both go through. Returns how many finished without an error.
     */
    private int raceWhileLocked(UUID enrollmentId, Callable<Void> first, Callable<Void> second) throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var started = new CountDownLatch(2);
            var futures = transaction.execute(s -> {
                enrollmentRepository.findByIdForUpdate(enrollmentId);
                var both = java.util.stream.Stream.of(first, second)
                        .map(task -> pool.submit(() -> { started.countDown(); return task.call(); })).toList();
                try {
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                    Thread.sleep(500);   // long enough for both to reach the row, or to have read past it
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return both;
            });
            int ok = 0;
            for (var f : java.util.Objects.requireNonNull(futures)) {
                try {
                    f.get(15, TimeUnit.SECONDS);
                    ok++;
                } catch (java.util.concurrent.ExecutionException refused) {
                    assertInstanceOf(IllegalStateException.class, refused.getCause());
                }
            }
            return ok;
        }
    }
}
