package pl.fireacademy.infrastructure.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

/** Removes files that no database row points at any more. */
@Component
public class OrphanFileSweeper {

    private static final Logger log = LoggerFactory.getLogger(OrphanFileSweeper.class);

    /**
     * A file younger than this is left alone. The set of known filenames is read before the folder is
     * listed, so an upload landing between the two would look orphaned — and deleting a photo somebody
     * just sent is far worse than sweeping it a day later.
     */
    private static final Duration GRACE = Duration.ofHours(1);

    private final FileStorageService storage;

    public OrphanFileSweeper(FileStorageService storage) {
        this.storage = storage;
    }

    /** @param known every filename a row still points at, read before this call */
    public int sweep(String folder, Set<String> known) {
        Instant cutoff = Instant.now().minus(GRACE);
        int removed = 0;
        for (String filename : storage.listFilenames(folder)) {
            if (known.contains(filename)) {
                continue;
            }
            try {
                if (storage.getLastModified(folder, filename).isAfter(cutoff)) {
                    continue;
                }
                storage.delete(folder, filename);
                removed++;
            } catch (IllegalArgumentException e) {
                // A name this service never wrote — nothing put it there but a hand. Skipped rather
                // than deleted, because we do not destroy files we cannot account for; caught rather
                // than propagated, because one stray name must not stop the rest of the pass.
                log.warn("Skipping unrecognised file in {}: {}", folder, filename);
            }
        }
        return removed;
    }
}
