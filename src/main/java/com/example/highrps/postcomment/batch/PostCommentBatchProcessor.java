package com.example.highrps.postcomment.batch;

import com.example.highrps.infrastructure.batch.EntityBatchProcessor;
import com.example.highrps.infrastructure.batch.UniqueConstraintConflictException;
import com.example.highrps.post.domain.PostEntity;
import com.example.highrps.post.domain.PostRepository;
import com.example.highrps.postcomment.command.PostCommentCommandResult;
import com.example.highrps.postcomment.domain.PostCommentEntity;
import com.example.highrps.postcomment.domain.PostCommentRepository;
import com.example.highrps.shared.redis.DeletionMarkerHandler;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Component
public class PostCommentBatchProcessor implements EntityBatchProcessor {

    private static final Logger log = LoggerFactory.getLogger(PostCommentBatchProcessor.class);
    private final PostCommentRepository postCommentRepository;
    private final PostRepository postRepository;
    private final JsonMapper jsonMapper;
    private final DeletionMarkerHandler deletionMarkerHandler;
    private final TransactionTemplate transactionTemplate;
    private final JdbcTemplate jdbcTemplate;

    public PostCommentBatchProcessor(
            PostCommentRepository postCommentRepository,
            PostRepository postRepository,
            JsonMapper jsonMapper,
            DeletionMarkerHandler deletionMarkerHandler,
            TransactionTemplate transactionTemplate,
            JdbcTemplate jdbcTemplate) {
        this.postCommentRepository = postCommentRepository;
        this.postRepository = postRepository;
        this.jsonMapper = jsonMapper;
        this.deletionMarkerHandler = deletionMarkerHandler;
        this.transactionTemplate = transactionTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public String getEntityType() {
        return "post-comment";
    }

    /**
     * Applies the last payload for each comment ID when its parent post exists.
     * Payloads with a deletion marker, invalid JSON, missing IDs, or a missing parent are skipped.
     * Update failures are caught after insertion is attempted, so a newly inserted row may remain.
     * Database failures propagate and roll back the batch.
     *
     * @param payloads serialized comment results
     * @throws UniqueConstraintConflictException if a candidate comment is absent after insertion and refetch
     */
    @Override
    public void processUpserts(List<String> payloads) {
        // ── Phase 1 (no transaction): parse payloads + tombstone filter ──────────
        // Redis calls and JSON parsing happen outside any DB transaction so we don't
        // hold a connection while doing non-DB work.
        List<ParsedComment> parsedComments = payloads.stream()
                .map(payload -> {
                    String cacheKey = extractKey(payload);
                    if (cacheKey != null) {
                        // Skip if tombstone exists
                        if (deletionMarkerHandler.isDeleted("post-comment", cacheKey)) {
                            log.debug("Skipping upsert for comment {} because recent tombstone present", cacheKey);
                            return null;
                        }
                    }
                    try {
                        PostCommentCommandResult result = jsonMapper.readValue(payload, PostCommentCommandResult.class);
                        return new ParsedComment(result.id(), result.postId(), result);
                    } catch (Exception e) {
                        log.warn("Failed to map post comment payload to result: {}", payload, e);
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .filter(p -> p.commentId() != null && p.postId() != null)
                .collect(Collectors.toMap(ParsedComment::commentId, Function.identity(), (a, b) -> b))
                .values()
                .stream()
                .toList();

        if (parsedComments.isEmpty()) {
            return;
        }

        // ── Phase 2 (transaction): DB reads + native insert + locked refetch + saveAll ─
        // Transaction is opened here — only wraps actual DB I/O.
        transactionTemplate.executeWithoutResult(status -> {
            // Step 2a: Fetch parent post IDs for new comments without loading associations
            Set<Long> allPostIds =
                    parsedComments.stream().map(ParsedComment::postId).collect(Collectors.toSet());
            Map<Long, Long> postInternalIdsByRefId =
                    postRepository.findIdPairsByPostRefIdIn(new ArrayList<>(allPostIds)).stream()
                            .collect(Collectors.toMap(row -> (Long) row[1], row -> (Long) row[0], (a, b) -> a));

            // Step 2b: Filter candidates that have a valid parent post (preserve skip for missing parent)
            List<ParsedComment> candidates = parsedComments.stream()
                    .filter(p -> {
                        if (!postInternalIdsByRefId.containsKey(p.postId())) {
                            log.warn(
                                    "Post not found for postRefId: {}, skipping commentRef: {}",
                                    p.postId(),
                                    p.commentId());
                            return false;
                        }
                        return true;
                    })
                    .collect(Collectors.toList());

            if (candidates.isEmpty()) {
                return;
            }

            // Sort by commentRefId to guarantee consistent lock-acquisition order.
            candidates.sort(Comparator.comparing(ParsedComment::commentId));

            List<Long> commentIds =
                    candidates.stream().map(ParsedComment::commentId).collect(Collectors.toList());

            // Step 2c: A replay can collide on both comment_ref_id and (title, post_id).
            // Ignore either insert conflict; the locked refetch below checks that our comment exists.
            String insertSql = "INSERT INTO post_comments "
                    + "(id, comment_ref_id, title, content, published, published_at, post_id, version, created_at, modified_at) "
                    + "VALUES (nextval('post_comments_seq'), ?, ?, ?, ?, ?, "
                    + "       (SELECT id FROM posts WHERE post_ref_id = ?), "
                    + "       0, now(), now()) "
                    + "ON CONFLICT DO NOTHING";

            jdbcTemplate.batchUpdate(insertSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    ParsedComment p = candidates.get(i);
                    PostCommentCommandResult r = p.result();
                    ps.setLong(1, p.commentId());
                    ps.setString(2, r.title());
                    ps.setString(3, r.content());
                    ps.setBoolean(4, r.published());
                    if (r.publishedAt() != null) {
                        ps.setObject(5, r.publishedAt().toLocalDateTime());
                    } else {
                        ps.setNull(5, Types.TIMESTAMP);
                    }
                    ps.setLong(6, p.postId());
                }

                @Override
                public int getBatchSize() {
                    return candidates.size();
                }
            });

            // Step 2d: Refetch under pessimistic write lock.
            List<PostCommentEntity> lockedComments = postCommentRepository.findByCommentRefIdInWithLock(commentIds);

            Map<Long, PostCommentEntity> lockedById = lockedComments.stream()
                    .collect(Collectors.toMap(PostCommentEntity::getCommentRefId, Function.identity(), (e1, e2) -> e1));

            // Step 2e: Assemble entities.
            List<PostCommentEntity> entitiesToSave = new ArrayList<>();
            for (ParsedComment parsed : candidates) {
                PostCommentEntity entity = lockedById.get(parsed.commentId());

                if (entity == null) {
                    // No row for this comment ID: fail the batch so the scheduler can retry it individually.
                    throw new UniqueConstraintConflictException(
                            "post-comment",
                            "uc_postcommententity_title",
                            List.of(
                                    parsed.result().title(),
                                    String.valueOf(postInternalIdsByRefId.get(parsed.postId()))));
                }

                try {
                    updateCommentEntity(parsed.result(), entity);
                    log.debug("Upserting comment with id: {}", parsed.commentId());
                    entitiesToSave.add(entity);
                } catch (Exception e) {
                    log.warn("Failed to update comment entity for id: {}", parsed.commentId(), e);
                    // Preserve existing skip-on-failure behaviour.
                }
            }

            // Step 2f: Save all (both new and updated)
            if (!entitiesToSave.isEmpty()) {
                try {
                    postCommentRepository.saveAll(entitiesToSave);
                    log.debug("Persisted batch of {} comment entities", entitiesToSave.size());
                } catch (Exception e) {
                    log.error("Failed to persist batch of {} comment entities", entitiesToSave.size(), e);
                    throw e;
                }
            }
        });
    }

    @Override
    public void processDeletes(List<String> keys) {
        if (keys.isEmpty()) return;
        try {
            List<Long> cacheKeysList = keys.stream()
                    .map(s -> s.split(":"))
                    .filter(parts -> parts.length == 2)
                    .map(parts -> {
                        try {
                            return Long.parseLong(parts[1]);
                        } catch (NumberFormatException e) {
                            log.warn("Failed to parse cache key: {}", String.join(":", parts), e);
                            return null;
                        }
                    })
                    .filter(Objects::nonNull)
                    .toList();

            if (cacheKeysList.isEmpty()) {
                return;
            }
            try {
                long deletedRows = postCommentRepository.deleteByCommentRefIdIn(cacheKeysList);
                log.debug("Deleted : {} comment entity for ids: {}", deletedRows, cacheKeysList);
            } catch (Exception e) {
                log.warn("Failed to delete comment entity for ids: {}", cacheKeysList, e);
            }
        } catch (Exception e) {
            log.warn("Failed to batch delete comment entities for keys: {}", keys, e);
        }
    }

    /**
     * Extracts the composite post and comment identifier from a comment payload.
     *
     * @param payload serialized comment event or command result
     * @return the composite key, or {@code null} when the payload has no usable identifiers
     */
    @Override
    public String extractKey(String payload) {
        try {
            var node = jsonMapper.readTree(payload);
            // PostCommentCreatedEvent uses 'commentId', but result uses 'id'
            String commentIdStr = node.has("commentId")
                    ? node.path("commentId").asString()
                    : node.path("id").asString();
            String postIdStr = node.path("postId").asString();
            if (commentIdStr.isEmpty() || postIdStr.isEmpty()) {
                log.warn("Missing 'id'/'commentId' or 'postId' field in comment payload: {}", payload);
                return null;
            }
            return postIdStr + ":" + commentIdStr;
        } catch (Exception e) {
            log.warn("Failed to extract key from comment payload", e);
            return null;
        }
    }

    private void updateCommentEntity(PostCommentCommandResult result, PostCommentEntity entity) {
        entity.setTitle(result.title());
        entity.setContent(result.content());
        entity.setPublished(result.published());
        entity.setPublishedAt(result.publishedAt());
        entity.setModifiedAt(result.modifiedAt());
    }

    private PostCommentEntity createCommentEntity(PostCommentCommandResult result, PostEntity postEntity) {
        PostCommentEntity entity = new PostCommentEntity(result.title(), result.content(), postEntity);
        entity.setCommentRefId(result.id());
        entity.setPublished(result.published());
        entity.setPublishedAt(result.publishedAt());
        entity.setCreatedAt(result.createdAt());
        entity.setModifiedAt(result.modifiedAt());
        return entity;
    }

    // Helper record to hold parsed data
    private record ParsedComment(Long commentId, Long postId, PostCommentCommandResult result) {}
}
