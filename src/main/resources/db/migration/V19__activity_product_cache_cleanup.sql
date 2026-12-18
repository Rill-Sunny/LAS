-- One durable cursor per cancelled activity. No product enumeration in the cancellation transaction.
CREATE TABLE activity_product_cache_cleanup (
    activity_id BIGINT PRIMARY KEY,
    last_product_id BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    completed_at DATETIME(3) NULL,
    INDEX idx_product_cleanup_pending (completed_at, activity_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- The catalog index includes status before product_id. Cleanup traverses all statuses in ID order.
CREATE INDEX idx_product_activity_cursor ON product(activity_id, product_id);
