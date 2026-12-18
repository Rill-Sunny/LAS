package com.limitactivitysystem.cache;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;

/** Writes a durable invalidation intent in the same transaction as the domain change. */
@Service
public class CacheInvalidationRecorder {
    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    public CacheInvalidationRecorder(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(String cacheIdentity) {
        events.publishEvent(new CacheInvalidationRecorded(persist(cacheIdentity)));
    }

    /** The existing retry scanner delivers these tasks without Redis I/O on the paging thread. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordDeferred(String cacheIdentity) {
        persist(cacheIdentity);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordLayouts(java.util.List<Long> sessions) {
        var keys = sessions.stream().distinct().sorted().map(id -> "las:seat-layout:" + id).toList();
        for (int start=0; start < keys.size(); start+=100) {
            var batch = keys.subList(start, Math.min(start+100, keys.size()));
            jdbc.update("INSERT INTO cache_generation(cache_identity,generation) VALUES "
                    + String.join(",", java.util.Collections.nCopies(batch.size(), "(?,1)"))
                    + " ON DUPLICATE KEY UPDATE generation=generation+1", batch.toArray());
            jdbc.update("INSERT INTO cache_invalidation_task(cache_identity,generation) "
                    + "SELECT cache_identity,generation FROM cache_generation WHERE cache_identity IN ("
                    + String.join(",", java.util.Collections.nCopies(batch.size(), "?")) + ")", batch.toArray());
        }
    }

    private long persist(String cacheIdentity) {
        jdbc.update("""
                INSERT INTO cache_generation(cache_identity, generation) VALUES (?, 1)
                ON DUPLICATE KEY UPDATE generation = generation + 1
                """, cacheIdentity);
        Long generation = jdbc.queryForObject(
                "SELECT generation FROM cache_generation WHERE cache_identity = ?", Long.class, cacheIdentity);
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO cache_invalidation_task(cache_identity, generation)
                    VALUES (?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, cacheIdentity);
            statement.setLong(2, generation);
            return statement;
        }, key);
        Number taskId = key.getKey();
        if (taskId == null) {
            throw new IllegalStateException("Cache invalidation task id was not generated");
        }
        return taskId.longValue();
    }

    public long currentGeneration(String cacheIdentity) {
        Long generation = jdbc.query("SELECT generation FROM cache_generation WHERE cache_identity = ?",
                result -> result.next() ? result.getLong(1) : null, cacheIdentity);
        return generation == null ? 0L : generation;
    }
}
