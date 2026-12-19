package com.limitactivitysystem.ticketorder.service;

import com.limitactivitysystem.ticketorder.exception.PaymentAdmissionException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentScopeGuardTest {
    private final PaymentScopeLookup orders = mock(PaymentScopeLookup.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final PaymentScopeGuard guard = new PaymentScopeGuard(redis, orders, meters, "test:", 4, 1, 2, 2);

    @Test void trustedOwnerMappingIsolatesSessionAndKeepsOnePermitForOthers() {
        when(orders.paymentScope(1L, 5L)).thenReturn(12L);
        when(orders.paymentScope(2L, 6L)).thenReturn(12L);
        when(orders.paymentScope(3L, 5L)).thenReturn(13L);
        var hot = guard.route(5L, 1L, nanos -> false);
        assertThat(hot.availablePermits()).isEqualTo(3);
        assertThat(guard.route(6L, 2L, nanos -> false)).isSameAs(hot);
        assertThatThrownBy(() -> guard.route(5L, 1L, nanos -> false)).isInstanceOf(PaymentAdmissionException.class);
        assertThat(guard.route(5L, 3L, nanos -> false)).isNotSameAs(hot);
        assertThat(guard.route(7L, 1L, nanos -> false)).isNotSameAs(hot);
    }

    @Test void rollingWindowIncludesEarlierTrafficButAllowsAFullInitialBurst() {
        var window = new PaymentScopeGuard.RollingWindow(100, 15);
        for (int i=0; i<100; i++) assertThat(window.record(0)).isTrue();
        assertThat(window.record(6_000_000_000L)).isFalse();
        assertThat(window.record(6_500_000_000L)).isTrue();

        var busy = new PaymentScopeGuard.RollingWindow(100, 15);
        for (int i=0; i<900; i++) assertThat(busy.record(i*1_000_000_000L/15)).isTrue();
        for (int i=0; i<3; i++) assertThat(busy.record(59_999_000_000L)).isTrue();
        assertThat(busy.record(59_999_000_000L)).isFalse();
    }

    @Test void saturationDiscardsSavedCreditButAnIdleLaneCanBurstAgain() {
        var budget = new PaymentScopeGuard.SessionBudget(100, 15, 0);
        for (int i = 0; i < 100; i++) assertThat(budget.allow(i * 30_000_000L)).isTrue();
        assertThat(budget.allow(3_000_000_000L)).isFalse();
        assertThat(budget.allow(6_460_000_000L)).isFalse();
        assertThat(budget.allow(6_480_000_000L)).isTrue();
        assertThat(budget.allow(6_500_000_000L)).isFalse();
        for (int i = 0; i < 100; i++) assertThat(budget.allow(14_000_000_000L)).isTrue();
    }

    @Test void delayedArrivalsWaitForTheRollingWindowWithoutBorrowingExtraCredit() {
        var budget = new PaymentScopeGuard.SessionBudget(100, 15, 0);
        for (int i = 0; i < 100; i++) assertThat(budget.allow(i * 60_000_000L)).isTrue();
        long now = 6_400_000_000L;
        assertThat(budget.allow(now)).isFalse();
        long delay = budget.nextDelay(now);
        assertThat(delay).isEqualTo(66_666_666L);
        assertThat(budget.allow(now + delay - 1)).isFalse();
        assertThat(budget.allow(now + delay)).isTrue();
        assertThat(budget.allow(now + delay)).isFalse();
        // The last rejected arrival was one nanosecond before the window opened.
        long next = budget.nextDelay(now + delay);
        assertThat(next).isEqualTo(66_666_666L);
        assertThat(budget.allow(now + delay + next - 1)).isFalse();
        assertThat(budget.allow(now + delay + next)).isTrue();
    }

    @Test void interruptedWaitAndExpiredBudgetReturnQueueCapacity() {
        var admission = new PaymentAdmission(1, 0, 1000, 10, meters);
        assertThat(admission.awaitSlot(System.nanoTime(), 1_000_000_000L)).isFalse();
        try {
            Thread.currentThread().interrupt();
            assertThat(admission.awaitSlot(System.nanoTime(), 1_000_000L)).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        try (var lease = admission.acquire(System.nanoTime(), new java.util.concurrent.Semaphore(1))) {
            assertThat(lease).isNotNull();
            assertThat(admission.awaitSlot(System.nanoTime(), 1_000_000L)).isFalse();
        }
    }

    @Test void steadyTrafficCanRunForFiveMinutesWithoutRejection() {
        var budget = new PaymentScopeGuard.SessionBudget(100, 15, 0);
        for (int i = 0; i < 4500; i++) assertThat(budget.allow(i * 1_000_000_000L / 15)).isTrue();
    }

    @SuppressWarnings("unchecked")
    @Test void distributedFrequencyAndLocalFallback() {
        when(redis.execute(any(RedisScript.class), eq(List.of("test:las:payment:rate:5"))))
                .thenReturn(3L).thenThrow(new RedisConnectionFailureException("offline"));
        assertThatThrownBy(() -> guard.route(5L, 1L, nanos -> false)).isInstanceOfSatisfying(PaymentAdmissionException.class,
                ex -> assertThat(ex.code().name()).isEqualTo("RATE_LIMITED"));
        verifyNoInteractions(orders);
        assertThat(guard.route(5L, 1L, nanos -> false)).isNotNull();
        assertThat(meters.get("las.payment.rate.fallback").counter().count()).isOne();
    }
}
