package com.limitactivitysystem.observability;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** Preserve Boot's Micrometer tracker and correlate Hikari's actual acquisition with the current attempt. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PaymentPoolMetrics implements MeterBinder {
    private final ObjectProvider<HikariDataSource> pools;

    public PaymentPoolMetrics(ObjectProvider<HikariDataSource> pools) { this.pools = pools; }

    @Override
    public void bindTo(MeterRegistry registry) {
        var factory = new MicrometerMetricsTrackerFactory(registry);
        pools.stream().forEach(pool -> {
            if (pool.getMetricRegistry() != null || pool.getMetricsTrackerFactory() != null) return;
            pool.setMetricsTrackerFactory((name, stats) -> new CorrelatedTracker(factory.create(name, stats)));
        });
    }

    record CorrelatedTracker(IMetricsTracker delegate) implements IMetricsTracker {
        @Override public void recordConnectionAcquiredNanos(long nanos) {
            delegate.recordConnectionAcquiredNanos(nanos);
            PaymentTiming.acquired(nanos);
            PaymentRequestTiming.acquired(nanos);
        }
        @Override public void recordConnectionTimeout() {
            delegate.recordConnectionTimeout();
            PaymentTiming.connectionTimeout();
        }
        @Override public void recordConnectionCreatedMillis(long ms) { delegate.recordConnectionCreatedMillis(ms); }
        @Override public void recordConnectionUsageMillis(long ms) { delegate.recordConnectionUsageMillis(ms); }
        @Override public void close() { delegate.close(); }
    }
}
