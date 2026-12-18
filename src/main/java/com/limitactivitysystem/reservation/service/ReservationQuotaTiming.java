package com.limitactivitysystem.reservation.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Measure from the first quota statement through commit or rollback, including any lock wait. */
final class ReservationQuotaTiming implements TransactionSynchronization {
    private static final Logger LOG = LoggerFactory.getLogger(ReservationQuotaTiming.class);
    private final long start = System.nanoTime();
    private long locked;

    static ReservationQuotaTiming start() {
        var observation = new ReservationQuotaTiming();
        TransactionSynchronizationManager.registerSynchronization(observation);
        return observation;
    }

    void locked() { locked = System.nanoTime(); }

    @Override public void afterCompletion(int status) {
        long end = System.nanoTime();
        LOG.atInfo().addKeyValue("quotaElapsedNs", end - start)
                .addKeyValue("quotaAccessNs", locked == 0 ? null : locked - start)
                .addKeyValue("quotaCompletion", status == STATUS_COMMITTED ? "committed" :
                        status == STATUS_ROLLED_BACK ? "rolled_back" : "unknown")
                .log("Free reservation quota timing");
    }
}
