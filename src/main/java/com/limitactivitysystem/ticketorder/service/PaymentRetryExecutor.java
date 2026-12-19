package com.limitactivitysystem.ticketorder.service;

import com.limitactivitysystem.observability.PaymentTelemetry;
import com.limitactivitysystem.ticketorder.dto.TicketPaymentResponse;
import com.limitactivitysystem.ticketorder.exception.PaymentConcurrencyException;
import com.limitactivitysystem.ticketorder.exception.PaymentConcurrencyException.Reason;
import com.limitactivitysystem.ticketorder.exception.TicketOrderException;
import com.limitactivitysystem.whitelist.exception.QualificationDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.limitactivitysystem.ticketorder.exception.PaymentAdmissionException;
import java.util.concurrent.TimeUnit;
import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

@Service
public class PaymentRetryExecutor {
    private static final int MAX_ATTEMPTS = 3;
    private final TicketPaymentTransactionService payment;
    private final PaymentRetryBackoff backoff;
    private final PaymentTelemetry telemetry;
    private final PaymentAdmission admission;
    private final PaymentScopeGuard scopeGuard;

    public PaymentRetryExecutor(TicketPaymentTransactionService payment, PaymentRetryBackoff backoff,
                                PaymentTelemetry telemetry, PaymentAdmission admission, PaymentScopeGuard scopeGuard) {
        this.payment = payment;
        this.backoff = backoff;
        this.telemetry = telemetry;
        this.admission = admission;
        this.scopeGuard = scopeGuard;
    }

    /** Every call crosses the payment proxy: REQUIRES_NEW must finish rollback before backoff. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TicketPaymentResponse pay(Long userId, Long orderId) {
        long started = System.nanoTime();
        int attempts = 0;
        Reason lastConflict = null;
        RuntimeException previous = null;
        boolean successful = false;
        try {
            admission.checkRate(userId);
            var scope = scopeGuard.route(userId, orderId, nanos -> admission.awaitSlot(started, nanos));
            while (true) {
                try (var lease = admission.acquire(started, scope)) {
                    if (lease == null) {
                        if (lastConflict != null) throw new PaymentConcurrencyException(lastConflict, attempts, previous);
                        throw new PaymentAdmissionException(PaymentAdmissionException.Code.CAPACITY_REJECTED);
                    }
                    if (lastConflict != null) telemetry.recordRetry(lastConflict);
                    attempts++;
                    try (var timing = telemetry.startAttempt(orderId, attempts)) {
                        try {
                            var result = payment.pay(orderId);
                            successful = true;
                            return result;
                        } catch (RuntimeException | Error failure) {
                            if (timing != null) timing.failed(failure);
                            if (!(failure instanceof RuntimeException error)
                                    || (timing != null && !timing.rolledBack())) throw failure;
                            Reason reason = retryReason(error);
                            if (reason == null) throw error;
                            lastConflict = reason;
                            previous = error;
                        }
                    }
                }
                if (attempts == MAX_ATTEMPTS ||
                        admission.remaining(started) <= TimeUnit.MILLISECONDS.toNanos(PaymentRetryBackoff.maxDelayMs(attempts))) {
                    throw new PaymentConcurrencyException(lastConflict, attempts, previous);
                }
                backoff.pause(attempts);
            }
        } finally {
            if (lastConflict != null) {
                telemetry.recordRetries(userId, orderId, attempts - 1, lastConflict, successful, System.nanoTime() - started);
            }
        }
    }

    private Reason retryReason(RuntimeException failure) {
        if (failure instanceof TicketOrderException || failure instanceof QualificationDeniedException) { return null; }
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                if (sql.getErrorCode() == 1213 && "40001".equals(sql.getSQLState())) { return Reason.DEADLOCK; }
                // Connector/J can report server error 1205 as a transaction rollback (SQLState 40001).
                if (sql.getErrorCode() == 1205 && ("HY000".equals(sql.getSQLState()) || "40001".equals(sql.getSQLState()))) {
                    return Reason.LOCK_WAIT_TIMEOUT;
                }
            }
        }
        return null;
    }
}
