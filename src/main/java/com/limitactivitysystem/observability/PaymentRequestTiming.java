package com.limitactivitysystem.observability;

import org.slf4j.LoggerFactory;

/** Correlate the synchronous payment request with the account read before entry to the service. */
public final class PaymentRequestTiming {
    private static final ThreadLocal<PaymentRequestTiming> CURRENT = new ThreadLocal<>();
    private boolean product;
    private long orderId;
    private long gate;
    private long routing;
    private long application;
    private long jwtPool = -1;
    private long jwtQuery;
    private long permit;
    private long returned;
    private boolean authenticating;

    static void start(boolean product) {
        var timing = new PaymentRequestTiming();
        timing.product = product;
        CURRENT.set(timing);
    }

    public static void checked(long nanos) {
        var timing = CURRENT.get();
        if (timing != null) timing.gate = nanos;
    }

    public static void routed(long nanos) {
        var timing = CURRENT.get();
        if (timing != null) timing.routing = nanos;
    }

    public static void processing(long id) {
        var timing = CURRENT.get();
        if (timing != null) {
            timing.orderId = id;
            timing.application = System.nanoTime();
        }
    }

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
                .addKeyValue("orderId", timing.orderId)
                .addKeyValue("storeCheckNs", timing.gate).addKeyValue("routingNs", timing.routing)
                .addKeyValue("serviceNs", timing.returned == 0 ? -1 : timing.returned - timing.application)
                .addKeyValue("jwtPoolNs", timing.jwtPool).addKeyValue("jwtAccountNs", timing.jwtQuery)
                .addKeyValue("permitNs", timing.permit).addKeyValue("httpStatus", status)
                .addKeyValue("responseNs", timing.returned == 0 ? -1 : end - timing.returned)
                .addKeyValue("requestNs", end - started).log(timing.product ? "Product payment request timing" : "Ticket payment request timing");
    }
}
