package com.example.highrps.shared.redis;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Centrally manages Redis deletion markers to prevent eventual consistency issues
 * between eager caches and async batch persistence.
 */
@Component
public class DeletionMarkerHandler {

    private static final Logger log = LoggerFactory.getLogger(DeletionMarkerHandler.class);
    private static final String MARKER_PREFIX = "deleted:";
    public static final Duration DEFAULT_TTL = Duration.ofSeconds(60);

    public static final String AUTHOR = "author";
    public static final String POST = "post";
    public static final String POST_COMMENT = "post-comment";

    private final RedisTemplate<String, String> redis;
    private final MeterRegistry meterRegistry;

    /**
     * Creates a handler backed by Redis with optional write timing.
     *
     * @param redis Redis operations used to store markers
     * @param meterRegistry registry used for marker write timers, or {@code null} to disable metrics
     */
    public DeletionMarkerHandler(RedisTemplate<String, String> redis, MeterRegistry meterRegistry) {
        this.redis = redis;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Marks an entity as deleted in Redis for a short duration.
     * Use this when a deletion is initiated to prevent old upserts from resurrecting the entity.
     */
    public void markDeleted(String entityType, String key) {
        String markerKey = markerKey(entityType, key);
        long start = System.nanoTime();
        try {
            redis.opsForValue().set(markerKey, "1", DEFAULT_TTL);
            if (meterRegistry != null) {
                Timer.builder("delete_marker_write")
                        .register(meterRegistry)
                        .record(Duration.ofNanos(System.nanoTime() - start));
            }
            log.debug("Marked entity as deleted in Redis: {}", markerKey);
        } catch (Exception e) {
            log.warn("Failed to mark entity as deleted in Redis: {}", markerKey, e);
        }
    }

    /**
     * Checks if an entity is currently marked as deleted in Redis.
     */
    public boolean isDeleted(String entityType, String key) {
        String markerKey = markerKey(entityType, key);
        try {
            return Boolean.TRUE.equals(redis.hasKey(markerKey));
        } catch (Exception e) {
            log.warn("Failed to check deletion marker in Redis: {}", markerKey, e);
            return false;
        }
    }

    /** Returns the marker key for operations that must check it atomically in Redis. */
    public static String markerKey(String entityType, String key) {
        Objects.requireNonNull(entityType, "entityType must not be null");
        Objects.requireNonNull(key, "key must not be null");
        return MARKER_PREFIX + entityType + ":" + key;
    }
}
