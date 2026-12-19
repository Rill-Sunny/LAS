package com.limitactivitysystem.ticketorder.service;

import com.limitactivitysystem.ticketorder.exception.PaymentAdmissionException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;

import static com.limitactivitysystem.ticketorder.exception.PaymentAdmissionException.Code.*;

/** A routing hint only. Ownership, lifecycle, quota and inventory still require the locked order. */
@Component
public class PaymentScopeGuard {
    private static final DefaultRedisScript<Long> COUNT = new DefaultRedisScript<>("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('PEXPIRE', KEYS[1], 1000) end
            return n
            """, Long.class);
    private final StringRedisTemplate redis;
    private final PaymentScopeLookup orders;
    private final MeterRegistry meters;
    private final String prefix;
    private final int limit;
    private final int rate;
    private final int userRate;
    private final int burst;
    private final HashMap<Long, Lane> lanes = new HashMap<>();

    public PaymentScopeGuard(StringRedisTemplate redis, PaymentScopeLookup orders, MeterRegistry meters,
            @Value("${cache.redis.key-prefix:}") String prefix,
            @Value("${payment.permits:4}") int permits, @Value("${payment.session-rate:15}") int rate,
            @Value("${payment.user-rate:100}") int userRate, @Value("${payment.session-burst:100}") int burst) {
        this.redis = redis;
        this.orders = orders;
        this.meters = meters;
        this.prefix = prefix;
        this.limit = Math.max(1, permits - 1);
        if (rate < 1 || burst < 1 || burst > 1000) throw new IllegalArgumentException("Invalid session admission budget");
        this.rate = rate;
        this.userRate = userRate;
        this.burst = burst;
    }

    Semaphore route(Long user, Long order, LongPredicate awaitSlot) {
        long started = System.nanoTime();
        try {
            return resolve(user, order, awaitSlot);
        } finally {
            com.limitactivitysystem.observability.PaymentRequestTiming.routed(System.nanoTime() - started);
        }
    }

    private Semaphore resolve(Long user, Long order, LongPredicate awaitSlot) {
        try {
            Long count = redis.execute(COUNT, List.of(prefix + "las:payment:rate:" + user));
            if (count != null && count > userRate) throw new PaymentAdmissionException(RATE_LIMITED);
        } catch (DataAccessException unavailable) {
            // The per-instance account check and session protection remain in force.
            meters.counter("las.payment.rate.fallback").increment();
        }
        Long session = orders.paymentScope(order, user);
        return reserve(session == null ? 0L : session, awaitSlot);
    }

    // Only the next caller may wait for a near-term slot. It owns neither a database
    // connection nor a transaction permit. Never sleep while holding the lanes lock.
    private Semaphore reserve(long session, LongPredicate awaitSlot) {
        Lane lane;
        long delay;
        synchronized (this) {
            lane = laneFor(session);
            long now = System.nanoTime();
            if (lane.pending) throw new PaymentAdmissionException(CAPACITY_REJECTED);
            if (lane.allow(now)) return lane.slots;
            delay = lane.budget.nextDelay(now);
            if (delay > TimeUnit.MILLISECONDS.toNanos(125)) throw new PaymentAdmissionException(CAPACITY_REJECTED);
            lane.pending = true;
        }
        try {
            if (awaitSlot.test(delay)) {
                synchronized (this) {
                    if (lane.allow(System.nanoTime())) return lane.slots;
                }
            }
            throw new PaymentAdmissionException(CAPACITY_REJECTED);
        } finally {
            synchronized (this) { lane.pending = false; }
        }
    }

    private Lane laneFor(long session) {
        long now = System.nanoTime();
        if (lanes.size() >= 4096 && !lanes.containsKey(session)) {
            lanes.values().removeIf(lane -> !lane.pending && now - lane.last > TimeUnit.MINUTES.toNanos(1)
                    && lane.slots.availablePermits() == limit);
            if (lanes.size() >= 4096) throw new PaymentAdmissionException(CAPACITY_REJECTED);
        }
        return lanes.computeIfAbsent(session, ignored -> new Lane(now));
    }

    // The long-term token budget alone allows a fresh full burst on top of a busy session.
    // Bound any rolling interval too. Allow 3% jitter around the nominal inter-arrival time.
    static final class RollingWindow {
        private final long[] starts;
        private final long interval;
        private int cursor;
        private int count;

        RollingWindow(int burst, int rate) {
            starts = new long[burst];
            interval = TimeUnit.SECONDS.toNanos(burst) * 97 / (rate * 100L);
        }

        long nextDelay(long now) {
            return count < starts.length ? 0 : Math.max(0, interval - (now - starts[cursor]));
        }

        boolean record(long now) {
            if (nextDelay(now) > 0) return false;
            starts[cursor] = now;
            cursor = (cursor + 1) % starts.length;
            count = Math.min(count + 1, starts.length);
            return true;
        }
    }

    private final class Lane {
        private final Semaphore slots = new Semaphore(limit, true);
        private final SessionBudget budget;
        private long last;
        private boolean pending;
        Lane(long now) {
            last = now;
            budget = new SessionBudget(burst, rate, now);
        }

        boolean allow(long now) {
            last = now;
            return budget.allow(now);
        }
    }

    static final class SessionBudget {
        private final RollingWindow recent;
        private final int burst;
        private final int rate;
        private double tokens;
        private long last;

        SessionBudget(int burst, int rate, long now) {
            this.burst = burst;
            this.rate = rate;
            this.tokens = burst;
            this.last = now;
            this.recent = new RollingWindow(burst, rate);
        }

        // Call immediately after allow(now) refreshed the token balance.
        long nextDelay(long now) {
            long refill = (long) Math.ceil((1 - tokens) * 1e9 / rate);
            return Math.max(recent.nextDelay(now), refill);
        }

        boolean allow(long now) {
            tokens = Math.min(burst, tokens + (now - last) / 1e9 * rate);
            last = now;
            if (tokens < 1) return false;
            if (!recent.record(now)) {
                // A full rolling window means the initial burst is spent. Do not
                // replay accumulated credit in a cluster when old entries expire.
                tokens = Math.min(tokens, 1);
                return false;
            }
            tokens--;
            return true;
        }
    }
}
