package com.limitactivitysystem.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;

@Component
public class OutboxRelayService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelayService.class);
    private final OutboxClaimService claims;
    private final OutboxPublisher publisher;
    private final int batchSize;
    private final int maxAttempts;
    private final int leaseSeconds;

    private final int slots;
    private final ThreadPoolExecutor senders;

    public OutboxRelayService(OutboxClaimService claims, OutboxPublisher publisher,
                              int batchSize, int maxAttempts, int leaseSeconds) {
        this(claims, publisher, batchSize, maxAttempts, leaseSeconds, 1, 10000);
    }

    @Autowired
    public OutboxRelayService(OutboxClaimService claims, OutboxPublisher publisher,
            @Value("${outbox.relay.batch-size:50}") int batchSize,
            @Value("${outbox.relay.max-attempts:8}") int maxAttempts,
            @Value("${outbox.relay.lease-seconds:60}") int leaseSeconds,
            @Value("${outbox.relay.send-slots:2}") int slots,
            @Value("${outbox.publisher-confirm-timeout-ms:10000}") long confirmMs) {
        if (slots < 1 || slots > 2 || confirmMs <= 0 || leaseSeconds * 1000L <= confirmMs
                || batchSize <= 0 || maxAttempts <= 0) throw new IllegalArgumentException("Invalid relay budget");
        this.slots = slots;
        this.senders = new ThreadPoolExecutor(slots, slots, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(slots), Thread.ofPlatform().daemon().name("relay-send-", 1).factory());
        senders.allowCoreThreadTimeOut(true);
        this.claims = claims;
        this.publisher = publisher;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
        this.leaseSeconds = leaseSeconds;
    }

    @Scheduled(scheduler = "relayScheduler", fixedDelayString = "${outbox.relay.scan-delay-ms:1000}",
            initialDelayString = "${outbox.relay.initial-delay-ms:1000}")
    public synchronized void publishClaimedEvents() {
        // Claim the next wave only after all workers have completed the preceding one.
        for (int remaining = batchSize; remaining > 0; ) {
            int limit = Math.min(remaining, slots);
            var wave = claims.claimBatch(limit, maxAttempts, leaseSeconds);
            if (wave.isEmpty()) return;
            remaining -= wave.size();
            if (slots == 1) {
                send(wave.getFirst());
            } else {
                var work = wave.stream().map(event -> CompletableFuture.runAsync(() -> send(event), senders))
                        .toArray(CompletableFuture<?>[]::new);
                CompletableFuture.allOf(work).join();
            }
            if (wave.size() < limit) return;
        }
    }

    @Override public synchronized void close() {
        senders.shutdown();
    }

    private void send(OutboxEvent event) {
        // Refresh immediately before I/O only if the original token is still live.
        if (!claims.renewForSend(event, leaseSeconds)) return;
        try {
            // claimBatch committed before network I/O; only a short completion transaction follows.
            publisher.publish(event);
            claims.markSent(event);
        } catch (RuntimeException failure) {
            int retryDelay = Math.min(300, 1 << Math.min(8, Math.max(0, event.getAttempts() - 1)));
            String reason = compactReason(failure);
            try {
                boolean recorded = claims.markFailed(event, maxAttempts, retryDelay, reason);
                if (recorded) {
                    log.warn("Outbox publish failed: eventId={} attempt={} retryDelaySeconds={} reason={}",
                            event.getEventId(), event.getAttempts(), retryDelay, reason);
                } else {
                    log.warn("Outbox claim expired before failure update: eventId={}", event.getEventId());
                }
            } catch (RuntimeException persistenceFailure) {
                failure.addSuppressed(persistenceFailure);
                log.error("Could not record outbox publish failure; lease expiry will recover it: eventId={} errorType={}",
                        event.getEventId(), persistenceFailure.getClass().getSimpleName());
            }
        }
    }

    private String compactReason(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) { root = root.getCause(); }
        String text = root.getClass().getSimpleName();
        return text.length() <= 1000 ? text : text.substring(0, 1000);
    }
}
