package pl.fireacademy.api.admin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pl.fireacademy.api.NotFoundException;
import pl.fireacademy.api.admin.EventDtos.*;
import pl.fireacademy.domain.enrollment.Enrollment;
import pl.fireacademy.domain.enrollment.EnrollmentRepository;
import pl.fireacademy.domain.event.*;
import pl.fireacademy.infrastructure.i18n.MessageService;
import pl.fireacademy.infrastructure.mail.EnrollmentMailService;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AdminEventServiceTest {

    @Mock private EventRepository eventRepository;
    @Mock private EventTypeRepository eventTypeRepository;
    @Mock private EnrollmentRepository enrollmentRepository;
    @Mock private EnrollmentMailService enrollmentMailService;
    @Mock private MessageService msg;

    @InjectMocks private AdminEventService service;

    private Event event;
    private EventType eventType;
    private UUID eventId;
    private UUID eventTypeId;

    @BeforeEach
    void setUp() throws Exception {
        eventId = UUID.randomUUID();
        eventTypeId = UUID.randomUUID();

        eventType = new EventType(EventCategory.TRAINING, "Trening personalny");
        setId(eventType, eventTypeId);

        event = new Event(EventCategory.TRAINING, eventType, LocalDate.now().plusDays(7));
        setId(event, eventId);
        event.setActive(true);
    }

    @Test
    void shouldGetAllEventsByCategory() {
        when(eventRepository.findByCategoryOrderByStartDateAsc(EventCategory.TRAINING)).thenReturn(List.of(event));
        when(enrollmentRepository.countByEventId(eventId)).thenReturn(3L);

        List<EventResponse> result = service.getAll(EventCategory.TRAINING);

        assertEquals(1, result.size());
        assertEquals("Trening personalny", result.getFirst().eventTypeName());
        assertEquals(3L, result.getFirst().enrollmentCount());
    }

    @Test
    void shouldCreateEventWithEventType() {
        CreateEventRequest request = new CreateEventRequest(
            eventTypeId, null, "Opis", EventCategory.TRAINING,
            LocalDate.now().plusDays(7), null, LocalTime.of(10, 0), LocalTime.of(11, 0),
            "Kraków", BigDecimal.valueOf(150), 6
        );

        when(eventTypeRepository.findById(eventTypeId)).thenReturn(Optional.of(eventType));
        when(eventRepository.save(any(Event.class))).thenAnswer(inv -> {
            Event e = inv.getArgument(0);
            setId(e, UUID.randomUUID());
            return e;
        });
        when(enrollmentRepository.countByEventId(any())).thenReturn(0L);

        EventResponse result = service.create(request);

        assertNotNull(result);
        verify(eventRepository).save(any(Event.class));
    }

    @Test
    void shouldCreateEventWithCustomName() {
        CreateEventRequest request = new CreateEventRequest(
            null, "Specjalny trening", "Opis", EventCategory.CAMP,
            LocalDate.now().plusDays(14), null, null, null,
            null, null, null
        );

        when(eventRepository.save(any(Event.class))).thenAnswer(inv -> {
            Event e = inv.getArgument(0);
            setId(e, UUID.randomUUID());
            return e;
        });
        when(enrollmentRepository.countByEventId(any())).thenReturn(0L);

        EventResponse result = service.create(request);

        assertNotNull(result);
    }

    @Test
    void shouldThrowWhenCreatingEventInThePast() {
        CreateEventRequest request = new CreateEventRequest(
            eventTypeId, null, null, EventCategory.TRAINING,
            LocalDate.now().minusDays(1), null, null, null,
            null, null, null
        );
        when(msg.get("event.date.past")).thenReturn("Data w przeszłości");

        var ex = assertThrows(IllegalArgumentException.class, () -> service.create(request));
        assertEquals("Data w przeszłości", ex.getMessage());
    }

    @Test
    void shouldThrowWhenNoEventTypeIdAndNoCustomName() {
        CreateEventRequest request = new CreateEventRequest(
            null, null, null, EventCategory.TRAINING,
            LocalDate.now().plusDays(7), null, null, null,
            null, null, null
        );
        when(msg.get("event.name.required")).thenReturn("Nazwa wymagana");

        var ex = assertThrows(IllegalArgumentException.class, () -> service.create(request));
        assertEquals("Nazwa wymagana", ex.getMessage());
    }

    @Test
    void shouldThrowWhenCustomNameIsBlank() {
        CreateEventRequest request = new CreateEventRequest(
            null, "   ", null, EventCategory.TRAINING,
            LocalDate.now().plusDays(7), null, null, null,
            null, null, null
        );
        when(msg.get("event.name.required")).thenReturn("Nazwa wymagana");

        assertThrows(IllegalArgumentException.class, () -> service.create(request));
    }

    @Test
    void shouldUpdateEventAndSendNotifications() {
        event.setLocation("Kraków");
        event.setPrice(BigDecimal.valueOf(100));
        Enrollment enrollment = mock(Enrollment.class);
        // The notification uses the current account data (display*), not the snapshot from enrollment time.
        when(enrollment.displayEmail()).thenReturn("user@test.com");
        when(enrollment.displayFirstName()).thenReturn("Jan");

        when(eventRepository.findById(eventId)).thenReturn(Optional.of(event));
        when(eventRepository.save(event)).thenReturn(event);
        when(enrollmentRepository.countByEventId(eventId)).thenReturn(1L);
        when(enrollmentRepository.findByEventIdOrderByCreatedAtDesc(eventId)).thenReturn(List.of(enrollment));

        UpdateEventRequest request = new UpdateEventRequest(
            eventTypeId, null, "Nowy opis",
            LocalDate.now().plusDays(14), null, null, null,
            "Warszawa", BigDecimal.valueOf(200), null
        );

        when(eventTypeRepository.findById(eventTypeId)).thenReturn(Optional.of(eventType));
        when(msg.get("email.change.date")).thenReturn("Data");
        when(msg.get("email.change.endDate")).thenReturn("Data końcowa");
        when(msg.get("email.change.startTime")).thenReturn("Godzina rozpoczęcia");
        when(msg.get("email.change.endTime")).thenReturn("Godzina zakończenia");
        when(msg.get("email.change.location")).thenReturn("Lokalizacja");
        when(msg.get("email.change.price")).thenReturn("Cena");
        when(msg.get("email.change.maxParticipants")).thenReturn("Max uczestników");
        when(msg.get("email.change.name")).thenReturn("Nazwa");

        service.update(eventId, request);

        verify(enrollmentMailService).sendEventModifications(
            eq(List.of(new EnrollmentMailService.BulkEventRecipient("user@test.com", "Jan"))),
            anyString(), anyString(), anyList(), any(), any());
        verify(enrollmentMailService).sendEventModificationAdminNotification(
            anyString(), anyString(), anyList(), any(), any());
    }

    @Test
    void shouldNotSendNotificationsWhenNoChanges() {
        LocalDate futureDate = LocalDate.now().plusDays(7);
        Event unchangedEvent = new Event(EventCategory.TRAINING, eventType, futureDate);
        setIdUnchecked(unchangedEvent, eventId);

        when(eventRepository.findById(eventId)).thenReturn(Optional.of(unchangedEvent));
        when(eventTypeRepository.findById(eventTypeId)).thenReturn(Optional.of(eventType));
        when(eventRepository.save(unchangedEvent)).thenReturn(unchangedEvent);
        when(enrollmentRepository.countByEventId(eventId)).thenReturn(0L);
        when(msg.get("email.change.name")).thenReturn("Nazwa");
        when(msg.get("email.change.date")).thenReturn("Data");
        when(msg.get("email.change.endDate")).thenReturn("Data końcowa");
        when(msg.get("email.change.startTime")).thenReturn("Godzina rozpoczęcia");
        when(msg.get("email.change.endTime")).thenReturn("Godzina zakończenia");
        when(msg.get("email.change.location")).thenReturn("Lokalizacja");
        when(msg.get("email.change.price")).thenReturn("Cena");
        when(msg.get("email.change.maxParticipants")).thenReturn("Max uczestników");

        UpdateEventRequest request = new UpdateEventRequest(
            eventTypeId, null, null,
            futureDate, null, null, null,
            null, null, null
        );

        service.update(eventId, request);

        verify(enrollmentMailService, never()).sendEventModifications(anyList(), any(), any(), anyList(), any(), any());
    }

    @Test
    void shouldToggleEventActive() {
        when(eventRepository.findById(eventId)).thenReturn(Optional.of(event));
        when(eventRepository.save(event)).thenReturn(event);
        when(enrollmentRepository.countByEventId(eventId)).thenReturn(0L);

        service.toggleActive(eventId);

        assertFalse(event.isActive());
    }

    @Test
    void shouldDeleteEventWithoutEnrollments() {
        when(eventRepository.findById(eventId)).thenReturn(Optional.of(event));
        when(enrollmentRepository.findByEventIdOrderByCreatedAtDesc(eventId)).thenReturn(List.of());

        service.delete(eventId, false);

        verify(eventRepository).delete(event);
        verify(enrollmentMailService, never()).sendEventCancellations(anyList(), any(), any(), any(), any());
    }

    @Test
    void shouldThrowWhenDeletingEventWithEnrollments() {
        Enrollment enrollment = mock(Enrollment.class);
        when(eventRepository.findById(eventId)).thenReturn(Optional.of(event));
        when(enrollmentRepository.findByEventIdOrderByCreatedAtDesc(eventId)).thenReturn(List.of(enrollment));
        when(msg.get("event.has.enrollments")).thenReturn("Ma zapisy");

        var ex = assertThrows(IllegalStateException.class, () -> service.delete(eventId, false));
        assertEquals("Ma zapisy", ex.getMessage());
        verify(eventRepository, never()).delete(any());
    }

    @Test
    void shouldForceDeleteFutureEventAndNotifyParticipants() {
        Enrollment enrollment = mock(Enrollment.class);
        when(enrollment.displayEmail()).thenReturn("user@test.com");
        when(enrollment.displayFirstName()).thenReturn("Jan");
        when(eventRepository.findById(eventId)).thenReturn(Optional.of(event));
        when(enrollmentRepository.findByEventIdOrderByCreatedAtDesc(eventId)).thenReturn(List.of(enrollment));

        service.delete(eventId, true);

        verify(enrollmentMailService).sendEventCancellations(
                eq(List.of(new EnrollmentMailService.BulkEventRecipient("user@test.com", "Jan"))), any(), any(),
                eq(EventCategory.TRAINING), eq(eventId.toString()));
        verify(enrollmentRepository).deleteByEventId(eventId);
        verify(eventRepository).delete(event);
    }

    @Test
    void shouldForceDeletePastEventWithoutNotifying() {
        event.setStartDate(LocalDate.now().minusDays(10));
        Enrollment enrollment = mock(Enrollment.class);
        when(eventRepository.findById(eventId)).thenReturn(Optional.of(event));
        when(enrollmentRepository.findByEventIdOrderByCreatedAtDesc(eventId)).thenReturn(List.of(enrollment));

        service.delete(eventId, true);

        verify(enrollmentMailService, never()).sendEventCancellations(anyList(), any(), any(), any(), any());
        verify(enrollmentRepository).deleteByEventId(eventId);
        verify(eventRepository).delete(event);
    }

    /**
     * A term that has already begun is still edited: its location changes, its price is corrected.
     * The guard must ask whether the date MOVED, not whether it is in the past — the form resends the
     * unchanged start date on every save, so asking the second question locks the whole record.
     */
    @Test
    void shouldAllowEditingAnEventThatHasAlreadyStarted() {
        LocalDate startedThreeDaysAgo = LocalDate.now().minusDays(3);
        Event running = new Event(EventCategory.TRAINING, eventType, startedThreeDaysAgo);
        running.setEndDate(LocalDate.now().plusDays(4));
        setIdUnchecked(running, eventId);

        when(eventRepository.findById(eventId)).thenReturn(Optional.of(running));
        when(eventTypeRepository.findById(eventTypeId)).thenReturn(Optional.of(eventType));
        when(eventRepository.save(running)).thenReturn(running);
        when(enrollmentRepository.countByEventId(eventId)).thenReturn(0L);
        stubChangeLabels();

        UpdateEventRequest request = new UpdateEventRequest(
            eventTypeId, null, "Sala nr 2, wejscie od podworza",
            startedThreeDaysAgo, LocalDate.now().plusDays(4), null, null,
            null, null, null
        );

        EventResponse result = service.update(eventId, request);

        assertNotNull(result);
        assertEquals("Sala nr 2, wejscie od podworza", running.getDescription());
    }

    @Test
    void shouldRejectMovingAnEventIntoThePast() {
        Event running = new Event(EventCategory.TRAINING, eventType, LocalDate.now().minusDays(3));
        setIdUnchecked(running, eventId);

        // Lenient: before the guard compares against the stored row it never reaches the repository.
        lenient().when(eventRepository.findById(eventId)).thenReturn(Optional.of(running));
        when(msg.get("event.date.past")).thenReturn("Data w przeszlosci");

        UpdateEventRequest request = new UpdateEventRequest(
            eventTypeId, null, null,
            LocalDate.now().minusDays(10), null, null, null,
            null, null, null
        );

        var ex = assertThrows(IllegalArgumentException.class, () -> service.update(eventId, request));
        assertEquals("Data w przeszlosci", ex.getMessage());
    }

    /**
     * Reading the row first is what makes the guard above possible, and it fixes a second thing on the
     * way: an unknown id used to answer 400 "the date is in the past" instead of 404.
     */
    @Test
    void shouldAnswerNotFoundBeforeCheckingTheDate() {
        UUID unknownId = UUID.randomUUID();
        when(eventRepository.findById(unknownId)).thenReturn(Optional.empty());
        lenient().when(msg.get("event.not.found")).thenReturn("Nie znaleziono");
        lenient().when(msg.get("event.date.past")).thenReturn("Data w przeszlosci");

        UpdateEventRequest request = new UpdateEventRequest(
            eventTypeId, null, null,
            LocalDate.now().minusDays(10), null, null, null,
            null, null, null
        );

        assertThrows(NotFoundException.class, () -> service.update(unknownId, request));
    }

    /**
     * One day, 18:00 to 10:00: a slip of the hand, and the site would show "18:00 – 10:00". Refused like
     * the same mistake on a recurring slot.
     */
    @Test
    void shouldRejectASingleDayEventThatEndsBeforeItStarts() {
        when(msg.get("event.time.end.before.start")).thenReturn("Koniec przed startem");
        CreateEventRequest request = new CreateEventRequest(
            eventTypeId, null, null, EventCategory.TRAINING,
            LocalDate.now().plusDays(7), null, LocalTime.of(18, 0), LocalTime.of(10, 0),
            null, null, null
        );

        var ex = assertThrows(IllegalArgumentException.class, () -> service.create(request));
        assertEquals("Koniec przed startem", ex.getMessage());
        verify(eventRepository, never()).save(any());
    }

    /** An end date equal to the start date is the same single day, and an end equal to the start is no length. */
    @Test
    void shouldRejectASingleDayEventThatEndsWhenItStarts() {
        when(msg.get("event.time.end.before.start")).thenReturn("Koniec przed startem");
        LocalDate day = LocalDate.now().plusDays(7);
        CreateEventRequest request = new CreateEventRequest(
            eventTypeId, null, null, EventCategory.TRAINING,
            day, day, LocalTime.of(18, 0), LocalTime.of(18, 0),
            null, null, null
        );

        assertThrows(IllegalArgumentException.class, () -> service.create(request));
    }

    /** A camp from the 19th 18:00 to the 24th 10:00 ends "earlier" in the day than it starts, and is fine. */
    @Test
    void shouldAllowAMultiDayEventToEndEarlierInTheDayThanItStarted() {
        when(eventTypeRepository.findById(eventTypeId)).thenReturn(Optional.of(eventType));
        when(eventRepository.save(any(Event.class))).thenAnswer(inv -> {
            Event saved = inv.getArgument(0);
            setIdUnchecked(saved, eventId);
            return saved;
        });
        LocalDate start = LocalDate.now().plusDays(7);
        CreateEventRequest request = new CreateEventRequest(
            eventTypeId, null, null, EventCategory.CAMP,
            start, start.plusDays(5), LocalTime.of(18, 0), LocalTime.of(10, 0),
            null, null, null
        );

        EventResponse result = service.create(request);

        assertEquals(LocalTime.of(10, 0), result.endTime());
    }

    @Test
    void shouldRejectEditingASingleDayEventToEndBeforeItStarts() {
        when(eventRepository.findById(eventId)).thenReturn(Optional.of(event));
        when(msg.get("event.time.end.before.start")).thenReturn("Koniec przed startem");
        UpdateEventRequest request = new UpdateEventRequest(
            eventTypeId, null, null,
            event.getStartDate(), null, LocalTime.of(18, 0), LocalTime.of(10, 0),
            null, null, null
        );

        var ex = assertThrows(IllegalArgumentException.class, () -> service.update(eventId, request));
        assertEquals("Koniec przed startem", ex.getMessage());
        verify(eventRepository, never()).save(any());
    }

    /** All eight labels are evaluated on every update, whether or not anything changed. */
    private void stubChangeLabels() {
        when(msg.get("email.change.name")).thenReturn("Nazwa");
        when(msg.get("email.change.date")).thenReturn("Data");
        when(msg.get("email.change.endDate")).thenReturn("Data koncowa");
        when(msg.get("email.change.startTime")).thenReturn("Godzina rozpoczecia");
        when(msg.get("email.change.endTime")).thenReturn("Godzina zakonczenia");
        when(msg.get("email.change.location")).thenReturn("Lokalizacja");
        when(msg.get("email.change.price")).thenReturn("Cena");
        when(msg.get("email.change.maxParticipants")).thenReturn("Max uczestnikow");
    }

    private static void setId(Object entity, UUID id) throws Exception {
        Field idField = entity.getClass().getDeclaredField("id");
        idField.setAccessible(true);
        idField.set(entity, id);
    }

    private static void setIdUnchecked(Object entity, UUID id) {
        try {
            setId(entity, id);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
