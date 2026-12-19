package com.limitactivitysystem.deployment;

import com.limitactivitysystem.observability.WorkloadMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Core readiness and direct-port write admission share the same check. Never retry a write here. */
@Component("transactionStore")
@Profile("docker")
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class TransactionStore extends OncePerRequestFilter implements HealthIndicator {
    private static final Pattern PAYMENT = Pattern.compile("/ticket-orders/[0-9]+/pay");
    private final JdbcTemplate jdbc;
    private final Optional<WorkloadMetrics> workload;
    private volatile boolean draining;
    private volatile long checked;
    private volatile boolean writable;

    public TransactionStore(DataSource dataSource, Optional<WorkloadMetrics> workload) {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(2);
        this.workload = workload;
    }

    @EventListener(ContextClosedEvent.class)
    public void drain() { draining = true; }

    private boolean available() {
        long last = checked;
        if (last != 0 && System.nanoTime() - last < TimeUnit.SECONDS.toNanos(1)) {
            return writable && !draining;
        }
        return refresh();
    }

    private synchronized boolean refresh() {
        if (draining) return false;
        if (checked == 0 || System.nanoTime() - checked >= TimeUnit.SECONDS.toNanos(1)) {
            try {
                // The application user has no read-only override. Verify the schema and UPDATE privilege too.
                writable = Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT NOT (@@global.read_only OR @@global.super_read_only OR @@session.transaction_read_only)",
                        Boolean.class)) && jdbc.update("UPDATE ticket_order SET status=status WHERE 1=0") == 0;
            } catch (DataAccessException failure) {
                writable = false;
            }
            checked = System.nanoTime();
        }
        return writable && !draining;
    }

    @Override public Health health() {
        return available() ? Health.up().build() : Health.down().build();
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                               FilterChain chain) throws IOException, ServletException {
        String method = request.getMethod();
        if (!"GET".equals(method) && !"HEAD".equals(method) && !"OPTIONS".equals(method)) {
            long started = System.nanoTime();
            boolean accepting = available();
            com.limitactivitysystem.observability.PaymentRequestTiming.checked(System.nanoTime() - started);
            if (!accepting) {
                reject(response, "TRANSACTION_UNAVAILABLE");
                return;
            }
            if (PAYMENT.matcher(request.getRequestURI()).matches()) {
                if (workload.isPresent() && workload.get().limitPublishing()) {
                    reject(response, "MESSAGE_BACKLOG");
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response, String code) throws IOException {
        response.setStatus(503);
        response.setHeader("Retry-After", "2");
        response.setContentType("application/problem+json");
        response.getWriter().write("{\"status\":503,\"code\":\"" + code + "\"}");
    }
}
