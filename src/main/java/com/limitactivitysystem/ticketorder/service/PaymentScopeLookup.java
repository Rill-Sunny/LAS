package com.limitactivitysystem.ticketorder.service;

import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.SQLException;

/** An advisory single-statement read. Payment always rechecks the locked order. */
@Repository
public class PaymentScopeLookup {
    private static final String SQL = "SELECT session_id FROM ticket_order WHERE order_id = ? AND buyer_id = ?";
    private final DataSource pool;

    public PaymentScopeLookup(DataSource pool) {
        this.pool = pool;
    }

    public Long paymentScope(long orderId, long buyerId) {
        // NOT_SUPPORTED may still synchronize Spring-aware lookups until pay() returns.
        // Borrow directly and close before entering either semaphore queue.
        try (var connection = pool.getConnection();
             var query = connection.prepareStatement(SQL)) {
            query.setLong(1, orderId);
            query.setLong(2, buyerId);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getLong(1) : null;
            }
        } catch (SQLException failure) {
            throw new UncategorizedSQLException("Resolve payment session", SQL, failure);
        }
    }
}
