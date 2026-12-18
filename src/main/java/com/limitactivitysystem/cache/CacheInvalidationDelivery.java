package com.limitactivitysystem.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import com.limitactivitysystem.cache.CacheInvalidationQueue.Task;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.stream.Collectors;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CacheInvalidationDelivery {
    private static final Logger LOG = LoggerFactory.getLogger(CacheInvalidationDelivery.class);
    private final CacheInvalidationQueue queue;
    private final RedisCacheStore redis;
    private final CacheMetrics metrics;
    private final int batchSize;

    public CacheInvalidationDelivery(CacheInvalidationQueue queue, RedisCacheStore redis, CacheMetrics metrics,
                                     @Value("${cache.invalidation.batch-size:20}") int batchSize) {
        this.queue = queue;
        this.redis = redis;
        this.metrics = metrics;
        this.batchSize = Math.max(1, Math.min(batchSize, 100));
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deliver(long taskId) {
        dispatch(queue.claim(taskId, 1));
    }

    @Scheduled(scheduler = "cacheScheduler", fixedDelayString = "${cache.invalidation.scan-delay-ms:5000}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void retryPending() {
        dispatch(queue.claim(null, batchSize));
    }

    private void dispatch(List<Task> tasks) {
        var delivered = new ArrayList<Task>();
        for (var group : tasks.stream().collect(Collectors.groupingBy(Task::key)).values()) {
            var newest = group.stream().max(Comparator.comparingLong(Task::generation)).orElseThrow();
            try {
                redis.invalidate(newest.key(), newest.generation());
                delivered.addAll(group);
            } catch (DataAccessException failure) {
                metrics.redisFailure(CacheMetrics.RedisOperation.INVALIDATE, failure);
                metrics.invalidationFailure(newest.key());
                LOG.warn("Cache invalidation pending taskId={} cause={}", newest.id(), failure.getClass().getSimpleName());
                queue.retry(group, failure.getClass().getSimpleName());
            }
        }
        if (!delivered.isEmpty()) queue.confirm(delivered);
    }
}
