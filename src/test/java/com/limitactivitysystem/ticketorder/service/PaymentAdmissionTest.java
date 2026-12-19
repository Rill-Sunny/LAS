package com.limitactivitysystem.ticketorder.service;

import com.limitactivitysystem.observability.PaymentTelemetry;
import com.limitactivitysystem.ticketorder.controller.TicketOrderRequestExceptionHandler;
import com.limitactivitysystem.ticketorder.exception.PaymentAdmissionException;
import com.limitactivitysystem.ticketorder.exception.PaymentConcurrencyException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;

import java.sql.SQLException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentAdmissionTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final TicketPaymentTransactionService payment = mock(TicketPaymentTransactionService.class);
    private final PaymentRetryBackoff backoff = mock(PaymentRetryBackoff.class);
    private final PaymentTelemetry telemetry = mock(PaymentTelemetry.class);
    private final PaymentAdmission gate = new PaymentAdmission(1, 0, 500, 2, registry);
    private final java.util.concurrent.Semaphore lane = new java.util.concurrent.Semaphore(1);
    private final PaymentScopeGuard guard = mock(PaymentScopeGuard.class);
    @org.junit.jupiter.api.BeforeEach void prepareScope() { when(guard.route(anyLong(), anyLong(), org.mockito.ArgumentMatchers.any())).thenReturn(lane); }
    private final PaymentRetryExecutor executor = new PaymentRetryExecutor(payment, backoff, telemetry, gate, guard);

    @Test void boundedEntryRejectsBeforeTransactionAndReturnsRetryAfter() {
        try (var held = gate.acquire(System.nanoTime(), lane)) {
            assertThat(held).isNotNull();
            assertRefusal(503, "CAPACITY_REJECTED");
            assertRefusal(503, "CAPACITY_REJECTED");
            assertRefusal(429, "RATE_LIMITED");
            verifyNoInteractions(payment);
        }
        executor.pay(2L, 1L);
        verify(payment).pay(1L);
    }

    private void assertRefusal(int status, String code) {
        assertThatThrownBy(() -> executor.pay(1L, 1L)).isInstanceOfSatisfying(PaymentAdmissionException.class, err -> {
            var response = new TicketOrderRequestExceptionHandler().admissionRejected(err);
            assertThat(response.getStatusCode().value()).isEqualTo(status);
            assertThat(response.getBody().getProperties()).containsEntry("code", code);
            assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        });
    }

    @Test void interruptedWaitDoesNotLeakAPlaceOrStartATransaction() {
        var queue = new PaymentAdmission(1, 1, 200, 3, registry);
        try (var held = queue.acquire(System.nanoTime(), lane)) {
            Thread.currentThread().interrupt();
            try {
                assertThat(queue.acquire(System.nanoTime(), lane)).isNull();
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally { Thread.interrupted(); }
        }
        try (var next = queue.acquire(System.nanoTime(), lane)) { assertThat(next).isNotNull(); }
        assertThat(queue.acquire(System.nanoTime() - TimeUnit.SECONDS.toNanos(1), lane)).isNull();
    }

    @Test void rollbackReleasesBeforeBackoffAndReacquiresForRetry() {
        when(payment.pay(1L)).thenThrow(conflict()).thenReturn(null);
        doAnswer(call -> {
            try (var other = gate.acquire(System.nanoTime(), lane)) { assertThat(other).isNotNull(); }
            return null;
        }).when(backoff).pause(1);
        executor.pay(1L, 1L);
        verify(payment, times(2)).pay(1L);
    }

    @Test void insufficientRetryBudgetIsStillATechnicalFailure() {
        var shortBudget = new PaymentAdmission(1, 0, 50, 5, registry);
        when(payment.pay(1L)).thenThrow(conflict());
        var retry = new PaymentRetryExecutor(payment, backoff, telemetry, shortBudget, guard);
        assertThatThrownBy(() -> retry.pay(1L, 1L)).isInstanceOf(PaymentConcurrencyException.class);
        verifyNoInteractions(backoff);
        try (var next = shortBudget.acquire(System.nanoTime(), lane)) { assertThat(next).isNotNull(); }
    }

    @Test void errorsReleaseBothSlotAndPermit() {
        when(payment.pay(1L)).thenThrow(new AssertionError("failure"));
        assertThatThrownBy(() -> executor.pay(1L, 1L)).isInstanceOf(AssertionError.class);
        try (var next = gate.acquire(System.nanoTime(), lane)) { assertThat(next).isNotNull(); }
    }

    private RuntimeException conflict() {
        return new CannotAcquireLockException("lock", new SQLException("deadlock", "40001", 1213));
    }
}
