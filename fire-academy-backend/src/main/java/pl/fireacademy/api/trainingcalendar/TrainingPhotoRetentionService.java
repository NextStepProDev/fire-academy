package pl.fireacademy.api.trainingcalendar;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.fireacademy.domain.training.TrainingComment;
import pl.fireacademy.domain.training.TrainingCommentRepository;
import pl.fireacademy.infrastructure.storage.FileStorageService;
import pl.fireacademy.infrastructure.storage.OrphanFileSweeper;

import java.time.Instant;
import java.util.List;

/**
 * Keeps the training photo folder honest, in two passes.
 * <p>
 * Photos are health data, and the retention promised in the privacy policy is 30 days — a promise
 * nothing else in the service would keep. The second pass is the one that matters for an audit:
 * every explicit unlink elsewhere waits for its transaction to commit, so a crash in between leaves
 * the file behind, and {@code LocalFileStorageService.delete} logs its failures rather than raising
 * them. Reconciling the folder against the rows turns every one of those races from a permanent leak
 * of somebody's health data into a file that survives at most one more night.
 * <p>
 * Both passes live here rather than on {@code TrainingPhotoRetentionScheduler} so that the only way
 * to reach them is from another bean, through the proxy that gives {@code @Transactional} its
 * meaning. A pass called from a sibling method of the scheduler would run without one, silently.
 */
@Service
public class TrainingPhotoRetentionService {

    private final TrainingCommentRepository commentRepository;
    private final FileStorageService storage;
    private final OrphanFileSweeper sweeper;

    public TrainingPhotoRetentionService(TrainingCommentRepository commentRepository,
                                         FileStorageService storage,
                                         OrphanFileSweeper sweeper) {
        this.commentRepository = commentRepository;
        this.storage = storage;
        this.sweeper = sweeper;
    }

    /**
     * Retention pass. The words stay — only the picture goes, because a comment reading "legs were
     * dead today" is still worth having a year on. A comment that was nothing but a photo has
     * nothing left to say and is removed whole; the CHECK constraint would refuse it anyway.
     */
    @Transactional
    public int deleteExpired() {
        List<TrainingComment> expired = commentRepository.findExpiredPhotos(Instant.now());
        for (TrainingComment comment : expired) {
            String filename = comment.getPhotoFilename();
            if (comment.getBody() == null) {
                commentRepository.delete(comment);
            } else {
                comment.clearPhoto();
                commentRepository.save(comment);
            }
            if (filename != null) {
                storage.delete(TrainingPhotoService.FOLDER, filename);
            }
        }
        return expired.size();
    }

    /** Files on disk that no row claims any more — the safety net under every other delete path. */
    @Transactional(readOnly = true)
    public int deleteOrphans() {
        return sweeper.sweep(TrainingPhotoService.FOLDER, commentRepository.findAllPhotoFilenames());
    }
}
