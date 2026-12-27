package pl.fireacademy.infrastructure.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import pl.fireacademy.domain.training.TrainingDeletionRepository;

import java.time.Duration;
import java.time.Instant;

/** Clears old "a training was deleted" notices from the 1-on-1 calendar: they are an alert feed, not an archive. */
@Component
public class TrainingDeletionCleanupScheduler {

    private static final Logger log = LoggerFactory.getLogger(TrainingDeletionCleanupScheduler.class);

    /** Long enough that a notice nobody has opened yet concerns a training whose day has almost always passed. */
    static final Duration RETENTION = Duration.ofDays(90);

    private final TrainingDeletionRepository deletionRepository;

    public TrainingDeletionCleanupScheduler(TrainingDeletionRepository deletionRepository) {
        this.deletionRepository = deletionRepository;
    }

    @Scheduled(cron = "0 15 3 * * *")
    @Transactional
    public void cleanupOldNotices() {
        int deleted = deletionRepository.deleteOlderThan(Instant.now().minus(RETENTION));
        if (deleted > 0) {
            log.info("Cleaned up {} old notices about deleted trainings", deleted);
        }
    }
}
