package pl.fireacademy.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
@EnableAsync
@EnableScheduling
public class AsyncConfig {

    private static final Logger log = LoggerFactory.getLogger(AsyncConfig.class);

    /** Mail about one person's own action: bookings, cancellations, welcome, notices to the organizer. */
    @Bean("mailExecutor")
    public Executor mailExecutor() {
        return mailPool("mail-", 2, 4, 100);
    }

    /**
     * Mail somebody is waiting for in order to get in: verification and password reset. Its own threads and queue,
     * so that no amount of other mail, and no slow delivery of it, stands in front of them.
     */
    @Bean("authMailExecutor")
    public Executor authMailExecutor() {
        return mailPool("mail-auth-", 2, 2, 100);
    }

    /**
     * Mail to a group: the newsletter, and every change that concerns all participants. One action is ONE task
     * looping over its recipients, so memory stays flat (one MimeMessage at a time per thread) and the pools
     * above are never flooded. Two threads, so that "today's session is cancelled" does not wait for a newsletter
     * to finish. The queue counts actions, not people; should it ever fill up, the caller sends the mail itself
     * rather than losing it.
     */
    @Bean("mailCampaignExecutor")
    public Executor mailCampaignExecutor() {
        ThreadPoolTaskExecutor executor = pool("mail-campaign-", 2, 2, 100);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * A full queue drops the mail and says so. The default policy throws into whoever submitted it, which is a
     * transaction in progress: a stranger's burst of bookings would then fail somebody else's registration.
     */
    private ThreadPoolTaskExecutor mailPool(String name, int core, int max, int queue) {
        ThreadPoolTaskExecutor executor = pool(name, core, max, queue);
        executor.setRejectedExecutionHandler((task, pool) ->
                log.error("MAIL_DELIVERY_FAILED: the {} queue is full, a mail was dropped", name));
        executor.initialize();
        return executor;
    }

    private ThreadPoolTaskExecutor pool(String name, int core, int max, int queue) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        executor.setThreadNamePrefix(name);
        executor.setTaskDecorator(loggingDecorator());
        return executor;
    }

    private TaskDecorator loggingDecorator() {
        return runnable -> () -> {
            try {
                runnable.run();
            } catch (Exception e) {
                log.error("Mail task failed unexpectedly — email was NOT sent", e);
            }
        };
    }
}
