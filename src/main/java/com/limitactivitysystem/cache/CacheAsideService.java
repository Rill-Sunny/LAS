package com.limitactivitysystem.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/** Cache-aside reads with bounded origin concurrency and a generation check before refill. */
@Service
public class CacheAsideService {
    private static final Logger LOG = LoggerFactory.getLogger(CacheAsideService.class);
    private final ReentrantLock[] stripes = new ReentrantLock[256];
    private final long waitNanos;
    private final RedisCacheStore cache;
    private final CacheInvalidationRecorder generations;
    private final ObjectMapper mapper;
    private final CacheMetrics metrics;
    private final Semaphore originSlots;

    public CacheAsideService(RedisCacheStore cache, CacheInvalidationRecorder generations,
                             ObjectMapper mapper, CacheMetrics metrics) {
        this(cache, generations, mapper, metrics, 6, 3000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CacheAsideService(RedisCacheStore cache, CacheInvalidationRecorder generations,
                             ObjectMapper mapper, CacheMetrics metrics,
                             @org.springframework.beans.factory.annotation.Value("${cache.origin.permits:6}") int permits,
                             @org.springframework.beans.factory.annotation.Value("${cache.origin.wait-ms:3000}") long waitMs) {
        if (permits < 1 || permits > 32 || waitMs < 1 || waitMs > 10000) {
            throw new IllegalArgumentException("Invalid cache origin budget");
        }
        this.originSlots = new Semaphore(permits, true);
        this.waitNanos = TimeUnit.MILLISECONDS.toNanos(waitMs);
        java.util.Arrays.setAll(stripes, ignored -> new ReentrantLock(true));
        this.cache = cache;
        this.generations = generations;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    public <T> T get(String cacheIdentity, Class<T> valueType, Supplier<T> loader) {
        return get(cacheIdentity, valueType, loader, false);
    }

    public <T> T get(String cacheIdentity, Class<T> valueType, Supplier<T> loader, boolean bypass) {
        // A transaction can have uncommitted generation changes. Bypass both cache reads and
        // fills until it completes so a rollback cannot publish transaction-local state.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            metrics.databaseFallback(cacheIdentity);
            return loader.get();
        }

        CacheRead<T> first = bypass ? CacheRead.unavailable() : read(cacheIdentity, valueType);
        if (first.hit()) {
            metrics.hit(cacheIdentity);
            return first.value();
        }

        long deadline = System.nanoTime() + waitNanos;
        var stripe = stripes[Math.floorMod(cacheIdentity.hashCode(), stripes.length)];
        try {
            if (!stripe.tryLock(0, TimeUnit.NANOSECONDS)) {
                // Followers wait for the current fill, then re-read Redis concurrently.
                // Never reuse the leader's value across a possible invalidation.
                lockUntil(stripe, deadline);
                if (first.available()) {
                    stripe.unlock();
                    first = read(cacheIdentity, valueType);
                    if (first.hit()) {
                        metrics.hit(cacheIdentity);
                        return first.value();
                    }
                    lockUntil(stripe, deadline);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CacheBackendBusyException();
        }
        try {
            boolean redisAvailable = first.available();
            if (redisAvailable) {
                CacheRead<T> second = read(cacheIdentity, valueType);
                if (second.hit()) {
                    metrics.hit(cacheIdentity);
                    return second.value();
                }
                redisAvailable = second.available();
            }

            metrics.miss(cacheIdentity);
            metrics.databaseFallback(cacheIdentity);
            acquire(deadline);
            try {
                if (!redisAvailable) return loader.get();
                long fillStartedAt = System.currentTimeMillis();
                long observedGeneration = generations.currentGeneration(cacheIdentity);
                try {
                    cache.prepareGeneration(cacheIdentity, observedGeneration);
                } catch (DataAccessException failure) {
                    metrics.redisFailure(CacheMetrics.RedisOperation.FILL, failure);
                    return loader.get();
                }
                T value = loader.get();
                long currentGeneration = generations.currentGeneration(cacheIdentity);
                if (currentGeneration == observedGeneration) {
                    try {
                        String serialized = mapper.writeValueAsString(new CacheEnvelope(currentGeneration, value != null, value));
                        Duration ttl = value == null
                                ? Duration.ofSeconds(3 + ThreadLocalRandom.current().nextInt(3))
                                : Duration.ofSeconds(30 + ThreadLocalRandom.current().nextInt(6));
                        cache.writeIfGenerationMatches(cacheIdentity, currentGeneration, serialized,
                                fillStartedAt + ttl.toMillis());
                    } catch (DataAccessException | JsonProcessingException failure) {
                        if (failure instanceof DataAccessException redisFailure) {
                            metrics.redisFailure(CacheMetrics.RedisOperation.FILL, redisFailure);
                        }
                        LOG.debug("Skipping Redis cache fill identity={} type={}", cacheIdentity,
                                failure.getClass().getSimpleName());
                    }
                }
                return value;
            } finally {
                originSlots.release();
            }
        } finally {
            stripe.unlock();
        }
    }

    public <T> T loadBatch(Supplier<T> loader) {
        acquire(System.nanoTime() + waitNanos);
        try {
            return loader.get();
        } finally {
            originSlots.release();
        }
    }

    private static void lockUntil(ReentrantLock stripe, long deadline) throws InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || !stripe.tryLock(remaining, TimeUnit.NANOSECONDS)) {
            throw new CacheBackendBusyException();
        }
    }

    private void acquire(long deadline) {
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !originSlots.tryAcquire(remaining, TimeUnit.NANOSECONDS)) {
                throw new CacheBackendBusyException();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CacheBackendBusyException();
        }
    }

    /** Lists reuse detail entries. Only detail requests populate them, avoiding scan pollution. */
    public <T> java.util.Map<String, T> readMany(java.util.Map<String, Long> versions, Class<T> type) {
        if (versions.isEmpty() || TransactionSynchronizationManager.isActualTransactionActive()) return java.util.Map.of();
        if (versions.size() > 100) throw new IllegalArgumentException("At most 100 cache identities");
        var hits = new java.util.HashMap<String, T>();
        try {
            cache.readMany(versions).forEach((key, raw) -> {
                try {
                    var envelope = mapper.readTree(raw);
                    if (envelope.path("found").asBoolean() && envelope.path("generation").asLong(-1) == versions.get(key)) {
                        var value = mapper.treeToValue(envelope.get("value"), type);
                        if (value != null) hits.put(key, value);
                    }
                } catch (JsonProcessingException | IllegalArgumentException ignored) {
                    LOG.debug("Discarding invalid batch cache entry {}", key);
                }
            });
        } catch (DataAccessException unavailable) {
            metrics.redisFailure(CacheMetrics.RedisOperation.READ, unavailable);
        }
        return hits;
    }

    private <T> CacheRead<T> read(String cacheIdentity, Class<T> valueType) {
        try {
            String serialized = cache.read(cacheIdentity);
            if (serialized == null) return CacheRead.miss();
            JsonNode envelope = mapper.readTree(serialized);
            if (!envelope.path("found").asBoolean(false)) return CacheRead.negativeHit();
            JsonNode value = envelope.get("value");
            if (value == null || value.isNull()) return CacheRead.miss();
            return CacheRead.hit(mapper.treeToValue(value, valueType));
        } catch (DataAccessException failure) {
            metrics.redisFailure(CacheMetrics.RedisOperation.READ, failure);
            LOG.debug("Redis cache read unavailable identity={} type={}", cacheIdentity,
                    failure.getClass().getSimpleName());
            return CacheRead.unavailable();
        } catch (JsonProcessingException | IllegalArgumentException malformed) {
            LOG.debug("Discarding malformed Redis cache entry identity={}", cacheIdentity);
            return CacheRead.miss();
        }
    }

    private record CacheEnvelope(long generation, boolean found, Object value) { }
    private record CacheRead<T>(boolean hit, T value, boolean available) {
        static <T> CacheRead<T> miss() { return new CacheRead<>(false, null, true); }
        static <T> CacheRead<T> unavailable() { return new CacheRead<>(false, null, false); }
        static <T> CacheRead<T> negativeHit() { return new CacheRead<>(true, null, true); }
        static <T> CacheRead<T> hit(T value) { return new CacheRead<>(true, value, true); }
    }
}
