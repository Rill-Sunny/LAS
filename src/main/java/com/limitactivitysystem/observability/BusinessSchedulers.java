package com.limitactivitysystem.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledFuture;

/** One periodic registration per job. No per-tick submissions or catch-up backlog. */
@Configuration(proxyBeanMethods = false)
public class BusinessSchedulers {
    private volatile boolean stopping;

    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
    void stopScheduling() { stopping = true; }

    private ThreadPoolTaskScheduler periodic(String name, MeterRegistry registry) {
        return lane(name, registry, () -> stopping);
    }

    @Bean ThreadPoolTaskScheduler taskScheduler(MeterRegistry registry) { return periodic("maintenance", registry); }
    @Bean ThreadPoolTaskScheduler relayScheduler(MeterRegistry registry) { return periodic("relay", registry); }
    @Bean ThreadPoolTaskScheduler cancellationScheduler(MeterRegistry registry) { return periodic("cancellation", registry); }
    @Bean ThreadPoolTaskScheduler cacheScheduler(MeterRegistry registry) { return periodic("cache", registry); }
    @Bean ThreadPoolTaskScheduler expiryScheduler(MeterRegistry registry) { return periodic("expiry", registry); }

    static ThreadPoolTaskScheduler lane(String name, MeterRegistry registry) {
        return lane(name, registry, () -> false);
    }

    private static ThreadPoolTaskScheduler lane(String name, MeterRegistry registry,
                                                 java.util.function.BooleanSupplier stopping) {
        var scheduler = new ThreadPoolTaskScheduler() {
            @Override
            public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
                return scheduleWithFixedDelay(task, getClock().instant(), delay);
            }

            @Override
            public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant start, Duration delay) {
                String job = task.toString();
                Timer lag = Timer.builder("business.schedule.lag").tag("lane", name).tag("job", job)
                        .publishPercentileHistogram().register(registry);
                return super.scheduleWithFixedDelay(new Runnable() {
                    private Instant due = start;
                    @Override public void run() {
                        if (stopping.getAsBoolean()) return;
                        Instant actual = getClock().instant();
                        Duration late = Duration.between(due, actual);
                        lag.record(late.isNegative() ? Duration.ZERO : late);
                        logger.debug("job=" + job + " scheduled=" + due + " started=" + actual);
                        try {
                            task.run();
                        } finally {
                            due = getClock().instant().plus(delay);
                        }
                    }
                }, start, delay);
            }
        };
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix(name + "-scheduled-");
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
