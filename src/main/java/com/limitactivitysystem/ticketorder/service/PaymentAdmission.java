package com.limitactivitysystem.ticketorder.service;

import com.limitactivitysystem.ticketorder.exception.PaymentAdmissionException;
import com.limitactivitysystem.observability.PaymentRequestTiming;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;

import static com.limitactivitysystem.ticketorder.exception.PaymentAdmissionException.Code.*;

@Component
public class PaymentAdmission {
    private final Semaphore permits;
    private final Semaphore places;
    private final AtomicInteger waiting = new AtomicInteger();
    private final long budget;
    private final int rate;
    private final MeterRegistry meters;
    private final HashMap<Long,Integer> requests = new HashMap<>();
    private long window = System.nanoTime();

    public PaymentAdmission(@Value("${payment.permits:4}") int limit,
                            @Value("${payment.queue:110}") int queue,
                            @Value("${payment.budget-ms:8000}") long budgetMs,
                            @Value("${payment.user-rate:100}") int rate, MeterRegistry meters) {
        if (limit < 1 || limit > 8 || queue < 0 || queue > 150 || budgetMs < 1 || budgetMs > 30000 || rate < 1) {
            throw new IllegalArgumentException("Invalid payment admission configuration");
        }
        this.meters = meters;
        this.rate = rate;
        this.budget = TimeUnit.MILLISECONDS.toNanos(budgetMs);
        permits = new Semaphore(limit, true);
        places = new Semaphore(limit + queue);
        meters.gauge("las.payment.available", permits, Semaphore::availablePermits);
        meters.gauge("las.payment.queued", waiting);
    }

    // One fixed second per instance. Never attach user IDs to metrics.
    synchronized void checkRate(Long user) {
        long now = System.nanoTime();
        if (now - window >= TimeUnit.SECONDS.toNanos(1)) {
            requests.clear();
            window = now;
        }
        if (requests.size() >= 10000 && !requests.containsKey(user)) {
            throw new PaymentAdmissionException(CAPACITY_REJECTED);
        }
        if (requests.merge(user, 1, Integer::sum) > rate) {
            throw new PaymentAdmissionException(RATE_LIMITED);
        }
    }

    long remaining(long start) { return budget - (System.nanoTime() - start); }

    boolean awaitSlot(long start, long nanos) {
        if (nanos <= 0 || nanos >= remaining(start) || !places.tryAcquire()) return false;
        waiting.incrementAndGet();
        try {
            TimeUnit.NANOSECONDS.sleep(nanos);
            return remaining(start) > 0;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            waiting.decrementAndGet();
            places.release();
        }
    }

    Lease acquire(long start, Semaphore scope) {
        long begin = System.nanoTime();
        boolean entered = places.tryAcquire();
        if (entered) waiting.incrementAndGet();
        boolean acquired = false;
        boolean inScope = false;
        try {
            long left = remaining(start);
            if (entered && left > 0) inScope = scope.tryAcquire(left, TimeUnit.NANOSECONDS);
            left = remaining(start);
            if (inScope && left > 0) acquired = permits.tryAcquire(left, TimeUnit.NANOSECONDS);
            return acquired ? new Lease(scope) : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (entered) waiting.decrementAndGet();
            if (inScope && !acquired) scope.release();
            if (entered && !acquired) places.release();
            PaymentRequestTiming.waited(System.nanoTime() - begin);
            try {
                meters.timer("las.payment.permit.wait", "result", acquired ? "acquired" : "refused")
                        .record(System.nanoTime() - begin, TimeUnit.NANOSECONDS);
            } catch (RuntimeException ignored) {
                // A failed metric must not strand a permit.
            }
        }
    }

    final class Lease implements AutoCloseable {
        private boolean closed;
        private final Semaphore scope;
        Lease(Semaphore scope) { this.scope = scope; }
        @Override public void close() {
            if (!closed) {
                closed = true;
                permits.release();
                scope.release();
                places.release();
            }
        }
    }
}
