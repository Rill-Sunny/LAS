package com.limitactivitysystem.cache;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** The next eligible timestamp doubles as a lease. Duplicate deliveries are generation-idempotent. */
@Service
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
public class CacheInvalidationQueue {
    record Task(long id, String key, long generation) { }
    private static final RowMapper<Task> ROW = (rs, row) -> new Task(rs.getLong("task_id"),
            rs.getString("cache_identity"), rs.getLong("generation"));
    private final JdbcTemplate jdbc;

    public CacheInvalidationQueue(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Task> claim(Long id, int limit) {
        // Explicit repair by ID can run as soon as Redis recovers. Background scans observe backoff.
        // Replaying a claimed ID is safe because Redis and confirmation are generation-idempotent.
        var rows = id == null ? jdbc.query("""
                SELECT task_id, cache_identity, generation FROM cache_invalidation_task
                WHERE completed_at IS NULL AND next_attempt_at <= CURRENT_TIMESTAMP(3)
                ORDER BY next_attempt_at, task_id LIMIT ? FOR UPDATE SKIP LOCKED
                """, ROW, limit) : jdbc.query("""
                SELECT task_id, cache_identity, generation FROM cache_invalidation_task
                WHERE task_id = ? AND completed_at IS NULL
                FOR UPDATE SKIP LOCKED
                """, ROW, id);
        if (!rows.isEmpty()) {
            jdbc.update("UPDATE cache_invalidation_task SET next_attempt_at=DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 30 SECOND)"
                    + " WHERE task_id IN (" + placeholders(rows) + ")", ids(rows));
        }
        return rows;
    }

    public void confirm(List<Task> delivered) {
        // A concurrent newer task is never included in the list of acknowledged IDs.
        if (!delivered.isEmpty()) {
            jdbc.update("UPDATE cache_invalidation_task SET completed_at=CURRENT_TIMESTAMP(3),last_error=NULL"
                    + " WHERE completed_at IS NULL AND task_id IN (" + placeholders(delivered) + ")", ids(delivered));
        }
    }

    public void retry(List<Task> failed, String reason) {
        jdbc.batchUpdate("""
                UPDATE cache_invalidation_task SET attempts=attempts+1,
                  next_attempt_at=DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 5 SECOND), last_error=?
                WHERE task_id=? AND completed_at IS NULL
                """, failed, failed.size(), (ps, task) -> {
            ps.setString(1, reason);
            ps.setLong(2, task.id());
        });
    }

    private static Object[] ids(List<Task> rows) {
        return rows.stream().map(Task::id).toArray();
    }

    private static String placeholders(List<Task> rows) {
        return String.join(",", java.util.Collections.nCopies(rows.size(), "?"));
    }
}
