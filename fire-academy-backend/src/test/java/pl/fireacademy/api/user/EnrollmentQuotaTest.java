package pl.fireacademy.api.user;

import org.junit.jupiter.api.Test;
import pl.fireacademy.infrastructure.i18n.MessageService;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class EnrollmentQuotaTest {

    @Test
    void shouldRefuseBookingsOverTheDailyLimitOfOneAccountOnly() {
        // Given
        var quota = new EnrollmentQuota(mock(MessageService.class));
        UUID looping = UUID.randomUUID();
        for (int i = 0; i < EnrollmentQuota.MAX_PER_DAY; i++) {
            quota.claim(looping);
        }

        // When / Then
        assertThrows(IllegalStateException.class, () -> quota.claim(looping));
        assertDoesNotThrow(() -> quota.claim(UUID.randomUUID()));
    }
}
