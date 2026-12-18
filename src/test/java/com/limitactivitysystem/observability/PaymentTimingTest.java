package com.limitactivitysystem.observability;

import com.zaxxer.hikari.metrics.IMetricsTracker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PaymentTimingTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @org.junit.jupiter.api.AfterEach void closeRegistry() { registry.close(); }

    @Test void acquisitionAndTimeoutAreReportedByPoolNotByProxyDuration() {
        var delegate = mock(IMetricsTracker.class);
        var tracker = new PaymentPoolMetrics.CorrelatedTracker(delegate);
        try (var attempt = new PaymentTiming(registry, 1, 1)) {
            tracker.recordConnectionAcquiredNanos(3000000000L);
            tracker.recordConnectionTimeout();
            attempt.failed(new IllegalStateException("Unable to start transaction"));
        }
        verify(delegate).recordConnectionTimeout();
        verify(delegate).recordConnectionAcquiredNanos(3000000000L);
        assertThat(registry.get("las.payment.attempts").tag("reason","CONNECTION_TIMEOUT").counter().count()).isOne();
        assertThat(registry.get("las.payment.phase").tag("phase","POOL_ACQUIRE").timer().totalTime(TimeUnit.SECONDS)).isEqualTo(3);
        assertThat(registry.find("las.payment.phase").tag("phase","ZONE_HELD").timer()).isNull();
    }

    @Test void eachZoneIsMeasuredAndOnlyActualTransactionsReportHoldAndCompletion() {
        TransactionSynchronizationManager.initSynchronization();
        try (var ignored = new PaymentTiming(registry, 4, 1)) {
            PaymentTiming.transactionEntered();
            PaymentTiming.lockZone(() -> 7);
            PaymentTiming.lockZone(() -> 8);
            var hook = TransactionSynchronizationManager.getSynchronizations().getFirst();
            hook.beforeCompletion();
            hook.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(registry.get("las.payment.phase").tag("phase","ZONE_WAIT").timer().count()).isEqualTo(2);
        for (String phase : new String[]{"FIRST_ZONE_WAIT","ZONE_HELD","COMMIT","TX_ENTRY"}) {
            assertThat(registry.get("las.payment.phase").tag("phase", phase).timer().count()).isOne();
        }
        assertThat(registry.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags())
                .allSatisfy(tag -> assertThat(tag.getKey()).isIn("phase", "reason")));
    }

    @Test void failedAttemptsDoNotLeakReasonsAcrossThreadReuse() {
        try (var t = new PaymentTiming(registry, 7, 1)) { t.failed(new SQLException("test", "40001", 1213)); }
        try (var t = new PaymentTiming(registry, 7, 2)) { PaymentTiming.invalidOrderTime(); }
        try (var t = new PaymentTiming(registry, 8, 1)) { PaymentTiming.purchaseLimit(); }
        try (var t = new PaymentTiming(registry, 9, 1)) { PaymentTiming.lockZone(() -> null); }
        for (String reason : new String[]{"DEADLOCK","ORDER_TIME","PURCHASE_LIMIT","NONE"}) {
            assertThat(registry.get("las.payment.attempts").tag("reason", reason).counter().count()).isOne();
        }
        assertThat(registry.find("las.payment.phase").tag("phase","ZONE_HELD").timer()).isNull();
    }
}
