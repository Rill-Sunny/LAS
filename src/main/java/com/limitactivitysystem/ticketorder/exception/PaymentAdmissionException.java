package com.limitactivitysystem.ticketorder.exception;

import org.springframework.http.HttpStatus;

/** May only be raised before the first payment transaction. */
public final class PaymentAdmissionException extends RuntimeException {
    public enum Code { RATE_LIMITED, CAPACITY_REJECTED }
    private final Code code;

    public PaymentAdmissionException(Code code) {
        super("Payment not started. Back off and check the original order before retrying.");
        this.code = code;
    }

    public Code code() { return code; }
    public HttpStatus status() {
        return code == Code.RATE_LIMITED ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.SERVICE_UNAVAILABLE;
    }
}
