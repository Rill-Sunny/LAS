package com.limitactivitysystem.observability;

import com.limitactivitysystem.outbox.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SchedulerIsolationTest {
    @Test void sixSlowConfirmsAreClaimedInWavesAndDoNotBlockOtherLanes() throws Exception {
        var registry = new SimpleMeterRegistry();
        var schedulers = List.of("relay", "expiry", "cache", "cancellation").stream()
                .map(name -> BusinessSchedulers.lane(name, registry)).toList();
        schedulers.forEach(s -> s.initialize());
        var claims = mock(OutboxClaimService.class);
        var publisher = mock(OutboxPublisher.class);
        var completed = new AtomicInteger();
        var claimed = new AtomicInteger();
        var peak = new AtomicInteger();
        var done = new CompletableFuture<Void>();
        when(claims.claimBatch(eq(2), eq(8), eq(60))).thenAnswer(invocation -> {
            assertThat(claimed.get()).isEqualTo(completed.get());
            claimed.addAndGet(2);
            return List.of(new OutboxEvent(), new OutboxEvent());
        });
        when(claims.renewForSend(any(), eq(60))).thenReturn(true);
        doAnswer(invocation -> {
            peak.accumulateAndGet(claimed.get() - completed.get(), Math::max);
            Thread.sleep(9800);
            completed.incrementAndGet();
            return null;
        }).when(publisher).publish(any());
        try (var relay = new OutboxRelayService(claims, publisher, 6, 8, 60, 2, 10000)) {
            var waits = new java.util.ArrayList<List<Long>>();
            for (var scheduler : schedulers.subList(1, 4)) {
                var samples = new CopyOnWriteArrayList<Long>();
                waits.add(samples);
                scheduler.scheduleWithFixedDelay(new Runnable() {
                    long due = System.nanoTime();
                    public void run() {
                        samples.add(Math.max(0L, System.nanoTime() - due));
                        due = System.nanoTime() + 100_000_000L;
                    }
                }, Duration.ofMillis(100));
            }
            schedulers.getFirst().scheduleWithFixedDelay(() -> {
                try { relay.publishClaimedEvents(); done.complete(null); }
                catch (Throwable problem) { done.completeExceptionally(problem); }
            }, Duration.ofMinutes(1));
            done.get(45, TimeUnit.SECONDS);
            assertThat(peak.get()).isEqualTo(2);
            verify(claims, times(6)).markSent(any());
            for (var lag : waits) {
                var ordered = lag.stream().sorted().toList();
                assertThat(ordered.size()).isGreaterThan(200);
                long p95 = ordered.get((int)Math.ceil(ordered.size() * 0.95) - 1);
                System.out.printf("Lane %d samples=%d lagP95Micros=%d%n", waits.indexOf(lag), ordered.size(), p95 / 1000);
                assertThat(p95).isLessThanOrEqualTo(100_000_000L);
            }
        } finally {
            schedulers.forEach(s -> s.shutdown());
            registry.close();
        }
    }

    @Test void lostLeaseIsNotSentAndLateConfirmCannotUndoFailure() {
        var claims = mock(OutboxClaimService.class);
        var publisher = mock(OutboxPublisher.class);
        var lost = new OutboxEvent();
        var active = new OutboxEvent();
        when(claims.claimBatch(2, 8, 60)).thenReturn(List.of(lost, active));
        when(claims.renewForSend(active, 60)).thenReturn(true);
        var confirm = new CompletableFuture<Boolean>();
        doAnswer(inv -> {
            try { return confirm.get(10, TimeUnit.MILLISECONDS); }
            catch (TimeoutException ex) { throw new IllegalStateException(ex); }
        }).when(publisher).publish(active);
        try (var relay = new OutboxRelayService(claims, publisher, 2, 8, 60, 2, 10)) {
            relay.publishClaimedEvents();
            confirm.complete(true);
            verify(publisher, never()).publish(lost);
            verify(claims).markFailed(active, 8, 1, "TimeoutException");
            verify(claims, never()).markSent(any());
        }
    }
}
