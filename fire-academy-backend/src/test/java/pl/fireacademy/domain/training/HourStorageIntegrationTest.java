package pl.fireacademy.domain.training;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.domain.event.Event;
import pl.fireacademy.domain.event.EventCategory;
import pl.fireacademy.domain.event.EventRepository;
import pl.fireacademy.domain.event.EventType;
import pl.fireacademy.domain.event.EventTypeRepository;
import pl.fireacademy.domain.user.User;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An hour of the day is a wall-clock time and lands in the TIME column exactly as entered.
 * <p>
 * With {@code hibernate.jdbc.time_zone: UTC} Hibernate bound a {@code LocalTime} through a UTC calendar, so
 * 18:00 was stored as 17:00 (the JVM runs on Europe/Warsaw, as the test task pins it). Reading back through
 * Hibernate undid the shift, so the screen looked right, but every plain SQL read was an hour early: the
 * GDPR export ({@code AdminUserDataExportService}) handed the client wrong hours. Found in the twin app
 * during manual testing, same configuration here.
 */
class HourStorageIntegrationTest extends BaseIntegrationTest {

    @Autowired private PersonalTrainingRepository trainings;
    @Autowired private TrainingDeletionRepository deletions;
    @Autowired private TrainingSlotRepository slots;
    @Autowired private EventRepository events;
    @Autowired private EventTypeRepository eventTypes;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager entityManager;

    private LocalTime column(String table, String column, UUID id) {
        return jdbc.queryForObject("SELECT " + column + " FROM " + table + " WHERE id = ?", LocalTime.class, id);
    }

    private PersonalTraining training() {
        User user = new User("czas-" + UUID.randomUUID() + "@fireacademy.test", "Ala", "Testowa", null);
        user.markEmailVerified();
        user.setAthlete(true);
        user = userRepository.save(user);
        PersonalTraining t = new PersonalTraining(user, TrainingKind.TRAINING, LocalDate.of(2027, 3, 10), "Siła", true);
        t.edit(LocalDate.of(2027, 3, 10), LocalTime.of(18, 0), LocalTime.of(19, 30), "Siła", null, null, true);
        return trainings.saveAndFlush(t);
    }

    private EventType eventType() {
        return eventTypes.saveAndFlush(new EventType(EventCategory.TRAINING, "Boks " + UUID.randomUUID()));
    }

    @Test
    void shouldStoreATrainingHourAsEntered() {
        PersonalTraining saved = training();

        assertEquals(LocalTime.of(18, 0), column("personal_trainings", "start_time", saved.getId()));
        assertEquals(LocalTime.of(19, 30), column("personal_trainings", "end_time", saved.getId()));
    }

    @Test
    void shouldStoreTheHourOfADeletedTrainingAsEntered() {
        TrainingDeletion deletion = deletions.saveAndFlush(new TrainingDeletion(training(), true));

        assertEquals(LocalTime.of(18, 0), column("training_deletions", "start_time", deletion.getId()));
    }

    @Test
    void shouldStoreASlotHourAsEntered() {
        TrainingSlot slot = new TrainingSlot(eventType(), 2, LocalTime.of(18, 0), 6);
        slot.setEndTime(LocalTime.of(19, 30));
        slot = slots.saveAndFlush(slot);

        assertEquals(LocalTime.of(18, 0), column("training_slots", "start_time", slot.getId()));
        assertEquals(LocalTime.of(19, 30), column("training_slots", "end_time", slot.getId()));
    }

    @Test
    void shouldStoreAnEventHourAsEntered() {
        Event event = new Event(EventCategory.TRAINING, eventType(), LocalDate.of(2027, 3, 10));
        event.setStartTime(LocalTime.of(18, 0));
        event.setEndTime(LocalTime.of(19, 30));
        event = events.saveAndFlush(event);

        assertEquals(LocalTime.of(18, 0), column("events", "start_time", event.getId()));
        assertEquals(LocalTime.of(19, 30), column("events", "end_time", event.getId()));
    }

    @Test
    void shouldReadBackAnHourWrittenWithPlainSql() {
        // The other direction: a row written outside Hibernate (a migration, a manual fix) must read as the
        // same hour through the entity.
        PersonalTraining saved = training();
        jdbc.update("UPDATE personal_trainings SET start_time = '07:15' WHERE id = ?", saved.getId());

        assertEquals(LocalTime.of(7, 15), trainings.findById(saved.getId()).orElseThrow().getStartTime());
    }

    /**
     * A query parameter is bound the same way as the column. The field annotations fix the column
     * only: a parameter compared with it (`t.startTime <= :hour`) stayed on the UTC-calendar binding,
     * an hour apart on this JVM (Europe/Warsaw, as the test task pins it). The type-code registration
     * in domain/training/package-info covers both.
     */
    @Test
    void shouldCompareAnHourParameterWithTheColumnAsEntered() {
        PersonalTraining saved = training();
        String jpql = "SELECT COUNT(t) FROM PersonalTraining t WHERE t.id = :id AND t.startTime <= :hour";

        assertEquals(1L, entityManager.createQuery(jpql, Long.class)
            .setParameter("id", saved.getId()).setParameter("hour", LocalTime.of(18, 30)).getSingleResult());
        assertEquals(0L, entityManager.createQuery(jpql, Long.class)
            .setParameter("id", saved.getId()).setParameter("hour", LocalTime.of(17, 30)).getSingleResult());
    }
}
