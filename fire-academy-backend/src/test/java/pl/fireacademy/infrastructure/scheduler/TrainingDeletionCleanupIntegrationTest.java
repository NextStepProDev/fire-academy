package pl.fireacademy.infrastructure.scheduler;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.domain.training.PersonalTraining;
import pl.fireacademy.domain.training.TrainingDeletion;
import pl.fireacademy.domain.training.TrainingDeletionRepository;
import pl.fireacademy.domain.training.TrainingKind;
import pl.fireacademy.domain.user.User;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TrainingDeletionCleanupIntegrationTest extends BaseIntegrationTest {

    @Autowired private TrainingDeletionCleanupScheduler scheduler;
    @Autowired private TrainingDeletionRepository deletionRepository;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void shouldRemoveOnlyNoticesPastTheRetentionPeriod() {
        var athlete = userRepository.save(new User("jan@fireacademy.test", "Jan", "Kowalski", "123456789"));
        noticeDeletedAgo(athlete, "Stary", TrainingDeletionCleanupScheduler.RETENTION.plusDays(1));
        noticeDeletedAgo(athlete, "Nowszy", TrainingDeletionCleanupScheduler.RETENTION.minusDays(1));

        scheduler.cleanupOldNotices();

        assertEquals(List.of("Nowszy"),
                deletionRepository.findAll().stream().map(TrainingDeletion::getTitle).toList());
    }

    /** {@code deleted_at} is not updatable through JPA, so the row is aged with plain SQL. */
    private void noticeDeletedAgo(User athlete, String title, Duration ago) {
        var notice = deletionRepository.save(new TrainingDeletion(
                new PersonalTraining(athlete, TrainingKind.TRAINING, LocalDate.now(), title, true), true));
        jdbc.update("UPDATE training_deletions SET deleted_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minus(ago)), notice.getId());
    }
}
