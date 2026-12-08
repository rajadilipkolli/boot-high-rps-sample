package com.example.highrps.post.domain;

import com.example.highrps.shared.redis.DeletionMarkerHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.convert.RedisConverter;
import org.springframework.data.redis.core.convert.RedisData;
import org.springframework.data.redis.core.convert.SimpleIndexedPropertyValue;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.GenericToStringSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Component;

/** Writes posts atomically while retaining the Redis repository's hash and index layout. */
@Component
public class PostRedisViewWriter {

    private static final String REDIS_TIME_MILLIS = """
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            """;
    private static final RedisScript<Long> FILL_DEADLINE =
            RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
                return 0
            end
            """ + REDIS_TIME_MILLIS + "return now + tonumber(ARGV[1])", Long.class);

    // Cleanup sets the marker and removes the hash together. A fill either runs before
    // cleanup (and gets removed) or sees the marker and leaves Redis untouched.
    // Use the same script for command writes: the repository's DEL then HSET would
    // otherwise expose a gap where a fallback could insert fields from an older view.
    private static final RedisScript<Long> WRITE = RedisScript.of("""
            local id, operation = ARGV[1], ARGV[2]
            if operation == 'delete' then
                redis.call('SET', KEYS[1], '1', 'EX', ARGV[3])
            elseif redis.call('EXISTS', KEYS[1]) == 1 then
                return 0
            elseif operation == 'fill' then
                """ + REDIS_TIME_MILLIS + """
                if now >= tonumber(ARGV[3]) or redis.call('EXISTS', KEYS[2]) == 1 then
                    return 0
                end
            end
            for _, index in ipairs(redis.call('SMEMBERS', KEYS[4])) do
                redis.call('SREM', index, id)
            end
            redis.call('DEL', KEYS[2], KEYS[4])
            if operation == 'delete' then
                redis.call('SREM', KEYS[3], id)
                return 1
            end
            for i = 4, #ARGV, 256 do
                redis.call('HSET', KEYS[2], unpack(ARGV, i, math.min(i + 255, #ARGV)))
            end
            redis.call('SADD', KEYS[3], id)
            for i = 5, #KEYS do
                redis.call('SADD', KEYS[i], id)
                redis.call('SADD', KEYS[4], KEYS[i])
            end
            return 1
            """, Long.class);
    private static final RedisSerializer<Long> RESULT_SERIALIZER = new GenericToStringSerializer<>(Long.class);

    private final RedisTemplate<String, String> redis;
    private final RedisConverter converter;

    public PostRedisViewWriter(RedisTemplate<String, String> redis, RedisConverter converter) {
        this.redis = redis;
        this.converter = converter;
    }

    /** Bounds an in-flight fill so it cannot outlive a marker written after the database read starts. */
    public long beginFill(Long postId) {
        Long deadline = redis.execute(
                FILL_DEADLINE,
                RedisSerializer.byteArray(),
                RESULT_SERIALIZER,
                List.of(DeletionMarkerHandler.markerKey(DeletionMarkerHandler.POST, postId.toString())),
                utf8(Long.toString(DeletionMarkerHandler.DEFAULT_TTL.toMillis())));
        return deadline == null ? 0 : deadline;
    }

    public void fillIfAbsent(PostRedis post, long deadline) {
        write(post, "fill", deadline);
    }

    public void saveUnlessDeleted(PostRedis post) {
        write(post, "save", 0);
    }

    /** Removes the view on the primary, without a repository read from a potentially lagging replica. */
    public void delete(Long postId) {
        String id = postId.toString();
        String keyspace = converter
                .getMappingContext()
                .getRequiredPersistentEntity(PostRedis.class)
                .getRequiredKeySpace();
        redis.execute(
                WRITE,
                RedisSerializer.byteArray(),
                RESULT_SERIALIZER,
                viewKeys(keyspace, id),
                utf8(id),
                utf8("delete"),
                utf8(Long.toString(DeletionMarkerHandler.DEFAULT_TTL.toSeconds())));
    }

    private void write(PostRedis post, String operation, long deadline) {
        RedisData data = new RedisData();
        converter.write(post, data);
        String id = post.getId().toString();
        List<String> keys = new ArrayList<>(viewKeys(data.getKeyspace(), id));
        for (var index : data.getIndexedData()) {
            if (index instanceof SimpleIndexedPropertyValue property && property.getValue() != null) {
                keys.add(index.getKeyPrefix() + ":" + property.getValue());
            }
        }

        List<byte[]> args = new ArrayList<>();
        args.add(utf8(id));
        args.add(utf8(operation));
        args.add(utf8(Long.toString(deadline)));
        data.getBucket().rawMap().forEach((field, value) -> {
            args.add(field);
            args.add(value);
        });
        redis.execute(WRITE, RedisSerializer.byteArray(), RESULT_SERIALIZER, keys, args.toArray());
    }

    private static List<String> viewKeys(String keyspace, String id) {
        // The deployment uses standalone Redis or Sentinel, as do the post reservation scripts.
        String hash = keyspace + ":" + id;
        return List.of(DeletionMarkerHandler.markerKey(DeletionMarkerHandler.POST, id), hash, keyspace, hash + ":idx");
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
