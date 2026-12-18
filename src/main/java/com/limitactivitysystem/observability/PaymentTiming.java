package com.limitactivitysystem.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.trace.Span;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** One synchronous REQUIRES_NEW attempt, including rollback, excluding backoff and inventory closure. */
public final class PaymentTiming implements AutoCloseable {
    public enum Phase { POOL_ACQUIRE, TX_ENTRY, QUALIFICATION, QUOTA, FIRST_ZONE_WAIT,
        ZONE_WAIT, ZONE_HELD, ALLOCATION, ISSUANCE, OUTBOX, COMMIT, ROLLBACK, ATTEMPT }
    private enum Reason { NONE, CONNECTION_TIMEOUT, DEADLOCK, LOCK_TIMEOUT, ORDER_TIME, PURCHASE_LIMIT, OTHER }
    private static final ThreadLocal<PaymentTiming> ACTIVE = new ThreadLocal<>();
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(PaymentTiming.class);
    private final PaymentTiming parent;
    private final MeterRegistry registry;
    private final long orderId;
    private final int attempt;
    private final long started = System.nanoTime();
    private final Map<Phase,Long> elapsed = new EnumMap<>(Phase.class);
    private final List<Long> zoneWaits = new ArrayList<>();
    private long firstZone;
    private Reason reason = Reason.NONE;
    private String completion = "NO_TRANSACTION";

    public PaymentTiming(MeterRegistry registry, long orderId, int attempt) {
        this.registry = registry;
        this.orderId = orderId;
        this.attempt = attempt;
        parent = ACTIVE.get();
        ACTIVE.set(this);
    }

    static void acquired(long nanos) {
        var current = ACTIVE.get();
        if (current != null) current.elapsed.putIfAbsent(Phase.POOL_ACQUIRE, nanos);
    }

    static void connectionTimeout() { mark(Reason.CONNECTION_TIMEOUT); }
    public static void invalidOrderTime() { mark(Reason.ORDER_TIME); }
    public static void purchaseLimit() { mark(Reason.PURCHASE_LIMIT); }

    private static void mark(Reason reason) {
        var current = ACTIVE.get();
        if (current != null) current.reason = reason;
    }

    public boolean rolledBack() { return "ROLLED_BACK".equals(completion); }

    public void failed(Throwable failure) {
        if (reason != Reason.NONE) return;
        reason = Reason.OTHER;
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 32; depth++, cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                if (sql.getErrorCode() == 1213) { reason = Reason.DEADLOCK; break; }
                if (sql.getErrorCode() == 1205) { reason = Reason.LOCK_TIMEOUT; break; }
            }
        }
    }

    public static void transactionEntered() {
        var current = ACTIVE.get();
        if (current == null || !TransactionSynchronizationManager.isSynchronizationActive()) return;
        current.elapsed.put(Phase.TX_ENTRY, System.nanoTime() - current.started);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            private long ending;
            @Override public void beforeCompletion() { ending = System.nanoTime(); }
            @Override public void afterCompletion(int status) {
                long now = System.nanoTime();
                current.completion = status == STATUS_COMMITTED ? "COMMITTED" :
                        status == STATUS_ROLLED_BACK ? "ROLLED_BACK" : "UNKNOWN";
                if (current.firstZone != 0) current.elapsed.put(Phase.ZONE_HELD, now - current.firstZone);
                if (ending != 0 && status != STATUS_UNKNOWN) {
                    current.elapsed.put(status == STATUS_COMMITTED ? Phase.COMMIT : Phase.ROLLBACK, now - ending);
                }
            }
        });
    }

    public static <T> T measure(Phase phase, Supplier<T> action) {
        var current = ACTIVE.get();
        if (current == null) return action.get();
        long start = System.nanoTime();
        try { return action.get(); }
        finally { current.elapsed.put(phase, System.nanoTime() - start); }
    }

    public static void run(Phase phase, Runnable action) {
        measure(phase, () -> { action.run(); return null; });
    }

    public static <T> T lockZone(Supplier<T> lock) {
        var current = ACTIVE.get();
        if (current == null) return lock.get();
        long start = System.nanoTime();
        boolean acquired = false;
        try {
            T row = lock.get();
            acquired = row != null;
            return row;
        } finally {
            long now = System.nanoTime();
            current.zoneWaits.add(now - start);
            current.elapsed.putIfAbsent(Phase.FIRST_ZONE_WAIT, now - start);
            if (acquired && current.firstZone == 0) current.firstZone = now;
        }
    }

    @Override public void close() {
        if (parent == null) ACTIVE.remove(); else ACTIVE.set(parent);
        elapsed.put(Phase.ATTEMPT, System.nanoTime() - started);
        // Emit only after transaction completion. Metrics have bounded dimensions.
        try {
            registry.counter("las.payment.attempts", "reason", reason.name()).increment();
            var span = Span.current();
            elapsed.forEach((phase, nanos) -> {
                record(phase, nanos);
                if (span.isRecording()) span.setAttribute("las.payment." + phase.name() + ".ns", nanos);
            });
            zoneWaits.forEach(wait -> record(Phase.ZONE_WAIT, wait));
            // BusinessTelemetry already sets orderId in MDC. Boot rejects duplicate JSON keys.
            var event = LOG.atInfo();
            if (org.slf4j.MDC.get("orderId") == null) event.addKeyValue("orderId", orderId);
            event.addKeyValue("attempt", attempt)
                    .addKeyValue("completion", completion).addKeyValue("reason", reason.name())
                    .addKeyValue("phaseNs", elapsed).addKeyValue("zoneWaitNs", zoneWaits)
                    .log("Ticket payment phases");
        } catch (RuntimeException error) {
            LOG.warn("Payment timing unavailable: {}", error.getClass().getSimpleName());
        }
    }

    private void record(Phase phase, long nanos) {
        registry.timer("las.payment.phase", "phase", phase.name()).record(nanos, TimeUnit.NANOSECONDS);
    }
}
