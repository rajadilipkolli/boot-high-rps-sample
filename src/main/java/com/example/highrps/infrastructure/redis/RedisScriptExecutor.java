package com.example.highrps.infrastructure.redis;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/** Utility class for executing Lua scripts against Redis */
@Component
public class RedisScriptExecutor {

    private final StringRedisTemplate redisTemplate;
    private final Map<String, RedisScript<?>> scriptCache = new ConcurrentHashMap<>();

    public RedisScriptExecutor(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Execute a Lua script with keys and args, returning a result of type T
     *
     * @param <T> The return type of the script
     * @param script The Lua script to execute
     * @param keys List of keys the script will access
     * @param args Additional arguments to pass to the script
     * @return The result of script execution
     */
    public <T> T executeScript(String script, List<String> keys, Object... args) {
        String cacheKey = script + "_" + Object.class.getName();
        @SuppressWarnings("unchecked")
        RedisScript<T> redisScript = (RedisScript<T>)
                scriptCache.computeIfAbsent(cacheKey, s -> new DefaultRedisScript<>(script, Object.class));
        return redisTemplate.execute(redisScript, keys, args);
    }

    /**
     * Execute a Lua script with explicit return type
     *
     * @param <T> The return type of the script
     * @param script The Lua script to execute
     * @param returnType The expected return type class
     * @param keys List of keys the script will access
     * @param args Additional arguments to pass to the script
     * @return The result of script execution
     */
    public <T> T executeScript(String script, Class<T> returnType, List<String> keys, Object... args) {
        String cacheKey = script + "_" + returnType.getName();
        @SuppressWarnings("unchecked")
        RedisScript<T> redisScript = (RedisScript<T>)
                scriptCache.computeIfAbsent(cacheKey, s -> new DefaultRedisScript<>(script, returnType));
        return redisTemplate.execute(redisScript, keys, args);
    }

    /**
     * Atomically increment a value within a range, wrapping around when it hits the max
     *
     * @param key The key to increment
     * @param min The minimum value (default 0)
     * @param max The maximum value (exclusive)
     * @return The new value after incrementing
     */
    public Long incrementWithinRange(String key, long min, long max) {
        String script = """
                local current = tonumber(redis.call('get', KEYS[1])) or ARGV[1] - 1
                current = current + 1
                if current >= tonumber(ARGV[2]) then
                    current = tonumber(ARGV[1])
                end
                redis.call('set', KEYS[1], current)
                return current
                """;
        return executeScript(script, Long.class, List.of(key), min, max);
    }

    /**
     * Set a value only if it doesn't exist or has expired
     *
     * @param key The key to set
     * @param value The value to set
     * @param ttlSeconds Time-to-live in seconds
     * @return true if set, false if already exists
     */
    public Boolean setIfNotExists(String key, String value, long ttlSeconds) {
        String script = """
                if redis.call('exists', KEYS[1]) == 0 then
                    redis.call('set', KEYS[1], ARGV[1], 'EX', ARGV[2])
                    return 1
                else
                    return 0
                end
                """;
        return executeScript(script, Boolean.class, List.of(key), value, ttlSeconds);
    }

    /**
     * Atomically reserves all specified keys or none if any key already exists.
     *
     * <p>Checks all {@code KEYS} in order before writing any key. If any key exists, returns the
     * 1-based index of the first existing key without modifying any keys. If no key exists, sets
     * every key to {@code ARGV[1]} with TTL {@code ARGV[2]} in seconds and returns {@code 0}.
     *
     * <p>Supported in Redis standalone and Sentinel configurations. For Redis Cluster, all keys
     * must hash to the exact same hash slot using a shared hash tag (e.g. {@code {tag}}). The current
     * post reservation keys do not have a shared hash tag and thus run against standalone or Sentinel.
     *
     * @param keys the keys to check and reserve in order
     * @param value the value to assign to each key upon successful reservation
     * @param ttl the duration to retain each reservation
     * @return 0 if all keys were reserved, or the 1-based index of the first existing key
     * @throws IllegalArgumentException if keys list is null or empty, value is null, or ttl is null or non-positive
     */
    public Long reserveAllOrNone(List<String> keys, String value, Duration ttl) {
        if (keys == null || keys.isEmpty() || keys.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("keys must not be null, empty, or contain null elements");
        }
        if (value == null) {
            throw new IllegalArgumentException("value must not be null");
        }
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl must be non-null and positive");
        }
        long ttlSeconds = ttl.toSeconds();
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttl in seconds must be positive");
        }

        String script = """
                for i = 1, #KEYS do
                    if redis.call('exists', KEYS[i]) == 1 then
                        return i
                    end
                end
                for i = 1, #KEYS do
                    redis.call('set', KEYS[i], ARGV[1], 'EX', ARGV[2])
                end
                return 0
                """;

        return executeScript(script, Long.class, keys, value, String.valueOf(ttlSeconds));
    }
}
