package pl.fireacademy.infrastructure.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import pl.fireacademy.api.auth.AuthService;
import pl.fireacademy.api.user.UserService;

import java.time.Instant;

/**
 * Daily: warns people whose account is one day short of the retention period and still unconfirmed,
 * then deletes the accounts that have outlived it (default 7 days, the same as in Climbing).
 *
 * <p>Runs on UTC so consecutive runs are always 24 hours apart. The reminder band is exactly a day
 * wide; on local time the DST changes would let an account slip past it or be reminded twice.
 */
@Component
public class UnverifiedAccountCleanupScheduler {
    private static final Logger log = LoggerFactory.getLogger(UnverifiedAccountCleanupScheduler.class);

    private final AuthService authService;
    private final UserService userService;
    private final int retentionDays;

    public UnverifiedAccountCleanupScheduler(AuthService authService, UserService userService,
                                             @Value("${app.unverified-account-retention-days:7}") int retentionDays) {
        this.authService = authService;
        this.userService = userService;
        this.retentionDays = retentionDays;
    }

    @Scheduled(cron = "0 50 2 * * *", zone = "UTC")
    public void sweep() {
        // One clock reading for both passes, so no account can fall between the two ranges.
        Instant now = Instant.now();
        int reminded = authService.sendVerificationReminders(now, retentionDays);
        int deleted = userService.purgeUnverifiedAccounts(now, retentionDays);
        if (reminded > 0 || deleted > 0) {
            log.info("Unverified accounts: {} reminder(s) queued, {} account(s) deleted (older than {} days)",
                    reminded, deleted, retentionDays);
        }
    }
}
