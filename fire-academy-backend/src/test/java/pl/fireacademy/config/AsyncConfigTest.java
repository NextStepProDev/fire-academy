package pl.fireacademy.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

/** Mail is best effort: whatever happens to it, the booking or registration behind it must go through. */
class AsyncConfigTest {

    private final AsyncConfig config = new AsyncConfig();

    @ParameterizedTest
    @ValueSource(strings = {"mailExecutor", "authMailExecutor"})
    void shouldNotFailTheCallerWhenTheQueueIsFull(String name) {
        var executor = (ThreadPoolTaskExecutor) (name.equals("mailExecutor") ? config.mailExecutor() : config.authMailExecutor());
        var release = new CountDownLatch(1);
        try {
            assertDoesNotThrow(() -> {
                for (int i = 0; i < 300; i++) {
                    executor.submit(() -> { release.await(); return null; });
                }
            });
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    /** The mail client waits without a limit by default, so a silent server would hold a sending thread for good. */
    @Test
    void shouldGiveUpOnAMailServerThatStopsAnswering() throws Exception {
        var yaml = new YamlPropertySourceLoader().load("app", new ClassPathResource("application.yml")).getFirst();
        for (String key : List.of("connectiontimeout", "timeout", "writetimeout")) {
            var value = yaml.getProperty("spring.mail.properties.mail.smtp." + key);
            assertNotNull(value, key);
            assertTrue(Integer.parseInt(value.toString()) <= 30_000, key);
        }
    }
}
