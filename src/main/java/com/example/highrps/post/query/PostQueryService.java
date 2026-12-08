package com.example.highrps.post.query;

import com.example.highrps.post.domain.PostRedis;
import com.example.highrps.post.domain.PostRedisRepository;
import com.example.highrps.post.domain.PostRedisViewWriter;
import com.example.highrps.post.domain.PostRepository;
import com.example.highrps.post.mapper.PostEntityToPostProjectionMapper;
import com.example.highrps.shared.ResourceNotFoundException;
import com.example.highrps.shared.redis.DeletionMarkerHandler;
import com.github.benmanes.caffeine.cache.Cache;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Query service for Post aggregate.
 * Handles all read operations with multi-layer caching strategy.
 */
@Service
public class PostQueryService {

    private static final Logger log = LoggerFactory.getLogger(PostQueryService.class);

    private final Cache<String, String> localCache;
    private final PostRedisRepository postRedisRepository;
    private final PostRedisViewWriter postRedisViewWriter;
    private final DeletionMarkerHandler deletionMarkerHandler;
    private final PostEntityToPostProjectionMapper postEntityToPostProjectionMapper;
    private final JsonMapper jsonMapper;
    private final PostRepository postRepository;
    private final TransactionTemplate readOnlyTransactionTemplate;

    /**
     * Creates a post query service backed by local, Redis, stream, and database views.
     *
     * @param localCache local post cache
     * @param postRedisRepository Redis post repository
     * @param postRedisViewWriter conditional writer for the Redis view
     * @param postRepository database post repository
     * @param jsonMapper serializer for cached values
     * @param deletionMarkerHandler handler for deleted aggregates
     * @param postEntityToPostProjectionMapper mapper for converting PostEntity to PostProjection
     * @param transactionManager transaction manager used strictly for database fallback reads
     */
    public PostQueryService(
            Cache<String, String> localCache,
            PostRedisRepository postRedisRepository,
            PostRedisViewWriter postRedisViewWriter,
            PostRepository postRepository,
            JsonMapper jsonMapper,
            DeletionMarkerHandler deletionMarkerHandler,
            PostEntityToPostProjectionMapper postEntityToPostProjectionMapper,
            PlatformTransactionManager transactionManager) {
        this.localCache = localCache;
        this.postRedisRepository = postRedisRepository;
        this.postRedisViewWriter = postRedisViewWriter;
        this.postRepository = postRepository;
        this.postEntityToPostProjectionMapper = postEntityToPostProjectionMapper;
        this.jsonMapper = jsonMapper;
        this.deletionMarkerHandler = deletionMarkerHandler;
        DefaultTransactionDefinition txDefinition = new DefaultTransactionDefinition();
        txDefinition.setReadOnly(true);
        this.readOnlyTransactionTemplate = new TransactionTemplate(transactionManager, txDefinition);
    }

    /**
     * Resolves a post from the read caches, stream state, or database and warms faster cache layers when possible.
     *
     * @param query the post ID query
     * @return the matching post serialized as JSON
     * @throws ResourceNotFoundException if the post is marked as deleted or cannot be found
     */
    public String getPost(PostQuery query) {
        Long postId = query.postId();
        log.debug("Querying post with id: {}", postId);

        // 1. Check tombstone (deleted posts)
        if (deletionMarkerHandler.isDeleted(DeletionMarkerHandler.POST, String.valueOf(postId))) {
            throw new ResourceNotFoundException("Post not found for id: " + postId);
        }

        // 2. Local cache (fastest)
        String cacheKey = String.valueOf(postId);
        String cached = localCache.getIfPresent(cacheKey);
        if (cached != null) {
            log.debug("Hit local cache for postId: {}", postId);
            return cached;
        }

        // 3. Redis materialized view (fast)
        Optional<PostRedis> redisPost = postRedisRepository.findById(postId);
        if (redisPost.isPresent()) {
            log.debug("Hit Redis for postId: {}", postId);
            PostProjection projection = fromRedis(redisPost.get());
            // Warm local cache and return JSON
            try {
                String jsonStr = jsonMapper.writeValueAsString(projection);
                localCache.put(cacheKey, jsonStr);
                return jsonStr;

            } catch (Exception e) {
                log.warn("Failed to serialize to JSON", e);
                throw new RuntimeException("Serialization error", e);
            }
        }

        long fillDeadline = 0;
        try {
            fillDeadline = postRedisViewWriter.beginFill(postId);
        } catch (Exception e) {
            log.warn("Failed to prepare Redis cache fill for postId: {}", postId, e);
        }

        // 5. Database fallback (open read-only transaction strictly for DB read & mapping)
        PostProjection projection = readOnlyTransactionTemplate.execute(status -> postRepository
                .findByPostRefId(postId)
                .map(entity -> {
                    log.debug("Hit DB for postId: {}", postId);
                    return postEntityToPostProjectionMapper.fromEntity(entity);
                })
                .orElse(null));
        if (projection == null) {
            throw new ResourceNotFoundException("Post not found for id: " + postId);
        }

        String jsonStr;
        try {
            jsonStr = jsonMapper.writeValueAsString(projection);
            localCache.put(cacheKey, jsonStr);
        } catch (Exception e) {
            throw new RuntimeException("Serialization error", e);
        }

        if (fillDeadline == 0) {
            return jsonStr;
        }
        try {
            PostRedis redisEntity = new PostRedis()
                    .setId(projection.postId())
                    .setTitle(projection.title())
                    .setContent(projection.content())
                    .setAuthorEmail(projection.authorEmail())
                    .setPublished(projection.published())
                    .setPublishedAt(projection.publishedAt())
                    .setDetails(projection.details())
                    .setTags(projection.tags())
                    .setCreatedAt(projection.createdAt())
                    .setModifiedAt(projection.modifiedAt());
            postRedisViewWriter.fillIfAbsent(redisEntity, fillDeadline);
        } catch (Exception e) {
            log.warn("Failed to warm Redis cache for postId: {}", postId, e);
        }
        return jsonStr;
    }

    /**
     * Checks whether a post exists across tombstone, local cache, Redis, and database index.
     *
     * @param postId the post identifier
     * @return {@code true} when the post exists
     */
    public boolean exists(Long postId) {
        String cacheKey = String.valueOf(postId);
        if (deletionMarkerHandler.isDeleted(DeletionMarkerHandler.POST, cacheKey)) {
            return false;
        }
        if (localCache.getIfPresent(cacheKey) != null) {
            return true;
        }
        if (postRedisRepository.existsById(postId)) {
            return true;
        }
        return Boolean.TRUE.equals(
                readOnlyTransactionTemplate.execute(status -> postRepository.existsByPostRefId(postId)));
    }

    /**
     * Maps a Redis post to its read projection.
     *
     * @param postRedis the cached post
     * @return the post projection
     */
    private PostProjection fromRedis(PostRedis postRedis) {
        return new PostProjection(
                postRedis.getId(),
                postRedis.getTitle(),
                postRedis.getContent(),
                postRedis.getAuthorEmail(),
                postRedis.isPublished(),
                postRedis.getPublishedAt(),
                postRedis.getCreatedAt(),
                postRedis.getModifiedAt(),
                postRedis.getDetails(),
                postRedis.getTags() != null ? postRedis.getTags() : List.of());
    }
}
