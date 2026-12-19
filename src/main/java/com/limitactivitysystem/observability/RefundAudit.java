package com.limitactivitysystem.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.Instant;

/** Bounded sentinel only. The independent full reconciliation remains authoritative. */
@Component
@ConditionalOnProperty(name = "observability.workload.enabled", havingValue = "true")
public class RefundAudit {
    private final JdbcTemplate jdbc;
    private volatile double violations = Double.NaN;
    private volatile long success;

    public RefundAudit(DataSource source, MeterRegistry registry) {
        jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(2);
        Gauge.builder("reconciliation.refund.differences", this, a -> a.violations).register(registry);
        Gauge.builder("reconciliation.refund.last.success", this, a -> a.success).baseUnit("seconds").register(registry);
    }

    @Scheduled(scheduler = "observabilityScheduler", fixedDelayString = "${observability.audit.delay-ms:30000}")
    public void inspect() {
        try {
            violations = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM
                    (SELECT refund_id,status FROM ticket_refund_request ORDER BY refund_id DESC LIMIT 100) r
                    WHERE r.status='SUCCEEDED' AND
                    (NOT EXISTS (SELECT 1 FROM ticket_refund_item i WHERE i.refund_id=r.refund_id)
                      OR EXISTS (SELECT 1 FROM ticket_refund_item i WHERE i.refund_id=r.refund_id AND i.status<>'SUCCEEDED'))
                    """, Integer.class);
            success = Instant.now().getEpochSecond();
        } catch (org.springframework.dao.DataAccessException unavailable) {
            violations = Double.NaN;
        }
    }
}
