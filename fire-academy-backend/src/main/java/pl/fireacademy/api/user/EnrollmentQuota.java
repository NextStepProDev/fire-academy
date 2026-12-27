package pl.fireacademy.api.user;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;
import pl.fireacademy.infrastructure.i18n.MessageService;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Daily ceiling on how many places one account can book, events and group trainings together.
 *
 * <p>Every booking mails the client and the organizer, and so does undoing it. Booking and cancelling
 * in a loop therefore spent the relay's daily allowance (500) within minutes, after which nobody got a
 * verification or password-reset mail. Only booking is counted: refusing a cancellation would trap
 * somebody in a reservation, and without a new booking there is nothing left to cancel.
 *
 * <p>In memory on purpose, like the mail quota in {@code AuthService}: a restart resetting it is harmless.
 */
@Component
public class EnrollmentQuota {

    static final int MAX_PER_DAY = 20;

    private final Cache<UUID, AtomicInteger> bookings = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofDays(1))
        .maximumSize(10_000)
        .build();

    private final MessageService msg;

    public EnrollmentQuota(MessageService msg) {
        this.msg = msg;
    }

    /** Call once the booking has passed every other check, so refused attempts cost nothing. */
    public void claim(UUID userId) {
        if (bookings.get(userId, k -> new AtomicInteger(0)).incrementAndGet() > MAX_PER_DAY) {
            throw new IllegalStateException(msg.get("enrollment.limit.daily"));
        }
    }
}
