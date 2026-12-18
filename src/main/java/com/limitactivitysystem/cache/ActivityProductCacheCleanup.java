package com.limitactivitysystem.cache;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ActivityProductCacheCleanup {
    private final JdbcTemplate jdbc;
    private final CacheInvalidationRecorder recorder;
    private final int pageSize;

    public ActivityProductCacheCleanup(JdbcTemplate jdbc, CacheInvalidationRecorder recorder,
                                       @Value("${cache.product.cleanup.page-size:20}") int pageSize) {
        this.jdbc = jdbc;
        this.recorder = recorder;
        this.pageSize = Math.max(1, Math.min(pageSize, 100));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(long activityId) {
        jdbc.update("INSERT INTO activity_product_cache_cleanup(activity_id) VALUES (?)", activityId);
    }

    // Only the cursor is locked. Persist generation changes and their delivery tasks with the checkpoint.
    @Scheduled(scheduler = "cacheScheduler", initialDelayString = "${cache.product.cleanup.initial-delay-ms:5000}",
               fixedDelayString = "${cache.product.cleanup.delay-ms:1000}")
    @Transactional(isolation = Isolation.READ_COMMITTED, propagation = Propagation.REQUIRES_NEW)
    public void processPage() {
        var tasks = jdbc.query("""
                SELECT activity_id, last_product_id FROM activity_product_cache_cleanup
                WHERE completed_at IS NULL ORDER BY activity_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (rs, row) -> new Cursor(rs.getLong(1), rs.getLong(2)));
        if (tasks.isEmpty()) return;
        var cursor = tasks.getFirst();
        var ids = jdbc.queryForList("""
                SELECT product_id FROM product WHERE activity_id=? AND product_id>?
                ORDER BY product_id LIMIT ?
                """, Long.class, cursor.activityId(), cursor.lastId(), pageSize);
        for (long productId : ids) recorder.recordDeferred("las:product:" + productId);
        jdbc.update("""
                UPDATE activity_product_cache_cleanup
                SET last_product_id=?, completed_at=IF(?,CURRENT_TIMESTAMP(3),NULL)
                WHERE activity_id=?
                """, ids.isEmpty() ? cursor.lastId() : ids.getLast(), ids.size() < pageSize, cursor.activityId());
    }

    private record Cursor(long activityId, long lastId) {}
}
