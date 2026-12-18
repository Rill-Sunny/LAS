package com.limitactivitysystem.observability;

import org.slf4j.LoggerFactory;

/** Correlate the synchronous payment request with the account read before entry to the service. */
public final class PaymentRequestTiming {
    private static final ThreadLocal<PaymentRequestTiming> CURRENT = new ThreadLocal<>();
    private long jwtPool = -1;
    private long jwtQuery;
    private long permit;
    private long returned;
    private boolean authenticating;

    static void start() { CURRENT.set(new PaymentRequestTiming()); }

    public static void authenticating(boolean enabled) {
        var timing = CURRENT.get();
        if (timing == null) return;
        timing.authenticating = enabled;
        timing.jwtQuery = enabled ? System.nanoTime() : System.nanoTime() - timing.jwtQuery;
    }

    static void acquired(long nanos) {
        var timing = CURRENT.get();
        if (timing != null && timing.authenticating) timing.jwtPool = nanos;
    }

    public static void waited(long nanos) {
        var timing = CURRENT.get();
        if (timing != null) timing.permit += nanos;
    }

    public static void returned() {
        var timing = CURRENT.get();
        if (timing != null) timing.returned = System.nanoTime();
    }

    static void finish(int status, long started) {
        var timing = CURRENT.get();
        CURRENT.remove();
        if (timing == null) return;
        long end = System.nanoTime();
        LoggerFactory.getLogger(PaymentRequestTiming.class).atInfo()
                .addKeyValue("jwtPoolNs", timing.jwtPool).addKeyValue("jwtAccountNs", timing.jwtQuery)
                .addKeyValue("permitNs", timing.permit).addKeyValue("httpStatus", status)
                .addKeyValue("responseNs", timing.returned == 0 ? -1 : end - timing.returned)
                .addKeyValue("requestNs", end - started).log("Ticket payment request timing");
    }
}
