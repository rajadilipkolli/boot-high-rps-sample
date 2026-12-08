package com.example.highrps.post.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.highrps.author.domain.AuthorEntity;
import com.example.highrps.common.AbstractIntegrationTest;
import com.example.highrps.infrastructure.batch.ScheduledBatchProcessor;
import com.example.highrps.post.command.PostCommandResult;
import com.example.highrps.post.domain.PostDetailsResponse;
import com.example.highrps.post.domain.PostRedis;
import com.example.highrps.post.query.PostProjection;
import com.example.highrps.shared.IdGenerator;
import com.example.highrps.shared.redis.DeletionMarkerHandler;
import java.io.UnsupportedEncodingException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

class PostControllerIT extends AbstractIntegrationTest {

    @BeforeEach
    void setUp() {
        super.clearDatabase();
    }

    /**
     * Verifies that the post creation endpoint persists a post.
     */
    @Test
    void createPost() {
        var result = mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .content("""
                        {
                          "title": "High RPS with Spring Boot",
                          "content": "This is a sample post content.",
                          "email": "junit@email.com",
                          "details": {
                            "detailsKey": "This is a summary",
                            "createdBy": "JunitIteration"
                          }
                        }
                        """)
                .uri("/api/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .exchange();

        result.assertThat()
                .hasStatus(HttpStatus.CREATED)
                .hasContentType(MediaType.APPLICATION_JSON)
                .containsHeader("Location");

        String location = result.getResponse().getHeader("Location");
        Long postId = Long.parseLong(location.substring(location.lastIndexOf('/') + 1));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            mockMvcTester
                    .get()
                    .uri("/api/posts/{postId}", postId)
                    .exchange()
                    .assertThat()
                    .hasStatus(HttpStatus.OK);
        });
    }

    @Test
    void getPostByPostIdNotFound() {
        mockMvcTester
                .get()
                .uri("/api/posts/{postId}", 999999L)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.NOT_FOUND)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    /**
     * Verifies the complete post API lifecycle.
     */
    @Test
    void crudPostResourcesAPICheck() {
        String title = "sample-post";
        String email = "test1@local.com";

        authorRepository.save(new AuthorEntity()
                .setEmail(email)
                .setFirstName("FirstName")
                .setLastName("LastName")
                .setMobile(9876543210L));

        // 1) Create a post
        AtomicReference<Long> postId = new AtomicReference<>();
        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
          {
            "title": "sample-post",
            "content": "Will be deleted later",
            "email": "test1@local.com",
            "details": {
                "detailsKey": "This is a summary",
                "createdBy": "JunitIteration"
            }
          }
          """)
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CREATED)
                .apply(result -> {
                    String location = result.getResponse().getHeader("Location");
                    assertThat(location).isNotNull();
                    assertThat(location).contains("/api/posts/");
                    postId.set(Long.valueOf(location.substring(location.lastIndexOf("/") + 1)));
                });

        // Ensure caches/redis are populated by hitting GET (which populates local cache and redis)
        mockMvcTester
                .get()
                .uri("/api/posts/{postId}", postId.get())
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.OK)
                .hasContentType(MediaType.APPLICATION_JSON)
                .bodyJson()
                .convertTo(PostProjection.class)
                .satisfies(postResponse -> {
                    assertThat(postResponse.postId()).isEqualTo(postId.get());
                    assertThat(postResponse.title()).isEqualTo(title);
                    assertThat(postResponse.content()).isEqualTo("Will be deleted later");
                    assertThat(postResponse.published()).isFalse();
                    assertThat(postResponse.publishedAt()).isNull();
                    assertThat(postResponse.createdAt()).isNotNull().isInstanceOf(LocalDateTime.class);
                    assertThat(postResponse.modifiedAt()).isNull();
                    assertThat(postResponse.tags()).isEmpty();
                    assertThat(postResponse.details()).isNotNull();
                    assertThat(postResponse.details().detailsKey()).isEqualTo("This is a summary");
                    assertThat(postResponse.details().createdBy()).isEqualTo("JunitIteration");
                });

        // Assert local cache and redis have the key
        String cacheKey = String.valueOf(postId.get());
        String cached = localCache.getIfPresent(cacheKey);
        assertThat(cached).isNotNull();
        // Redis may be populated synchronously or asynchronously depending on timing and listener implementation.
        // Make the test robust by awaiting eventual consistency.
        await().atMost(Duration.ofSeconds(45))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    PostRedis value = postRedisRepository.findById(postId.get()).orElse(null);
                    assertThat(value).isNotNull();
                    assertThat(value.getContent()).isEqualTo("Will be deleted later");
                    assertThat(value.isPublished()).isFalse();
                    assertThat(value.getPublishedAt()).isNull();
                    assertThat(value.getCreatedAt()).isNotNull().isInstanceOf(LocalDateTime.class);
                    assertThat(value.getModifiedAt()).isNull();
                });

        // 2) Update the post via the new PUT endpoint to change content
        mockMvcTester
                .put()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts/" + postId.get())
                .content("""
                        {
                            "postId": %d,
                            "title": "sample-post",
                            "content": "Updated content before delete",
                            "email": "test1@local.com",
                            "published": true,
                            "details": {
                                "detailsKey": "This is a summary",
                                "createdBy": "Some additional info"
                            }
                        }
                        """.formatted(postId.get()))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.OK)
                .bodyJson()
                .convertTo(PostCommandResult.class)
                .satisfies(resp -> {
                    assertThat(resp.content()).isEqualTo("Updated content before delete");
                    assertThat(resp.modifiedAt()).isNotNull().isInstanceOf(LocalDateTime.class);
                });

        // Redis may be updated asynchronously via Kafka; await the updated aggregate.
        await().atMost(Duration.ofSeconds(45))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    PostRedis value = postRedisRepository.findById(postId.get()).orElse(null);
                    assertThat(value).isNotNull();
                    assertThat(value.getContent()).isEqualTo("Updated content before delete");
                    assertThat(value.isPublished()).isTrue();
                    assertThat(value.getPublishedAt()).isNotNull().isInstanceOf(LocalDateTime.class);
                    assertThat(value.getCreatedAt()).isNotNull().isInstanceOf(LocalDateTime.class);
                    assertThat(value.getModifiedAt()).isNotNull().isInstanceOf(LocalDateTime.class);
                    assertThat(value.getModifiedAt()).isAfter(value.getCreatedAt());
                });

        // 3) Delete the post
        mockMvcTester
                .delete()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts/{postId}", postId.get())
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.NO_CONTENT);

        assertThat(redisTemplate.hasKey("deleted:" + DeletionMarkerHandler.POST + ":" + postId.get()))
                .isTrue();

        // 4) Subsequent GET should return 404 immediately due to synchronous cache invalidation and tombstone marker
        mockMvcTester
                .get()
                .uri("/api/posts/{postId}", postId.get())
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.NOT_FOUND)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);

        // Wait for deletion to propagate (DB entry removed, redis key removed, local cache invalidated)
        await().atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    assertThat(postRepository.existsByPostRefId(postId.get())).isFalse();
                    assertThat(postRedisRepository.existsById(postId.get())).isFalse();
                    assertThat(localCache.getIfPresent(cacheKey)).isNull();
                });

        // Also assert local cache and redis no longer have the key
        assertThat(localCache.getIfPresent(cacheKey)).isNull();
    }

    /**
     * Verifies post mutations are reflected in stream and cache state.
     */
    @Test
    void crudPostResourcesWithStateCheck() {
        String title = "delete-me";
        String email = "test@local.com";

        AuthorEntity entity = new AuthorEntity()
                .setEmail(email)
                .setFirstName("FirstName")
                .setLastName("LastName")
                .setMobile(9876543210L);
        entity.setCreatedAt(LocalDateTime.now());
        authorRepository.save(entity);

        // 1) Create a post
        AtomicReference<Long> postId = new AtomicReference<>();
        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
          {
            "title": "delete-me",
            "content": "Will be deleted",
            "email": "test@local.com",
            "published": false,
            "publishedAt": null,
            "details": {
                "detailsKey": "This is a summary",
                "createdBy": "JunitIteration"
            },
            "tags": [
               {
                 "tagName": "java",
                 "tagDescription": "beautiful programming language"
               },
               {
                 "tagName": "spring",
                 "tagDescription": "the best framework"
               }
             ]
          }
          """)
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CREATED)
                .apply(result -> {
                    String location = result.getResponse().getHeader("Location");
                    assertThat(location).isNotNull();
                    assertThat(location).contains("/api/posts/");
                    postId.set(Long.valueOf(location.substring(location.lastIndexOf("/") + 1)));
                });

        // Ensure caches/redis are populated by hitting GET (which populates local cache and redis)
        mockMvcTester
                .get()
                .uri("/api/posts/{postId}", postId.get())
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.OK)
                .hasContentType(MediaType.APPLICATION_JSON)
                .bodyJson()
                .convertTo(PostProjection.class)
                .satisfies(postResponse -> {
                    assertThat(postResponse.postId()).isEqualTo(postId.get());
                    assertThat(postResponse.title()).isEqualTo(title);
                    assertThat(postResponse.content()).isEqualTo("Will be deleted");
                    assertThat(postResponse.published()).isFalse();
                    assertThat(postResponse.publishedAt()).isNull();
                    assertThat(postResponse.tags()).isNotEmpty().hasSize(2);
                    PostDetailsResponse details = postResponse.details();
                    assertThat(details).isNotNull();
                    assertThat(details.detailsKey()).isEqualTo("This is a summary");
                    assertThat(details.createdBy()).isEqualTo("JunitIteration");
                });

        // Assert local cache and redis have the cacheKey
        String cacheKey = String.valueOf(postId.get());
        String cached = localCache.getIfPresent(cacheKey);
        assertThat(cached).isNotNull();
        // as redis will take a short moment to be populated due to async nature, it should go through kafka and in
        // AggregatesToRedisListener value is set
        await().atMost(Duration.ofSeconds(45))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() ->
                        assertThat(postRedisRepository.findById(postId.get())).isPresent());

        await().atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    scheduledBatchProcessors.forEach(ScheduledBatchProcessor::processBatch);
                    assertThat(postRepository.existsByPostRefId(postId.get())).isTrue();
                    assertThat(tagRepository.count()).isEqualTo(2);
                    assertThat(postTagRepository.countByPostEntity_Title(title)).isEqualTo(2);
                });

        // 2) Update the post via the new PUT endpoint to change content
        mockMvcTester
                .put()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts/{postId}", postId.get())
                .content("""
                        {
                          "postId": %d,
                          "title": "%s",
                          "content": "Updated content before delete",
                          "email": "test@local.com",
                          "published": true,
                          "details": {
                            "detailsKey": "This is a summary",
                            "createdBy": "JunitIteration"
                          }
                        }
                        """.formatted(postId.get(), title))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.OK)
                .bodyJson()
                .convertTo(PostCommandResult.class)
                .satisfies(postResponse -> {
                    assertThat(postResponse.content()).isEqualTo("Updated content before delete");
                    assertThat(postResponse.published()).isTrue();
                    assertThat(postResponse.publishedAt()).isNotNull();
                });

        await().atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    scheduledBatchProcessors.forEach(ScheduledBatchProcessor::processBatch);
                    assertThat(postRepository.existsByPostRefId(postId.get())).isTrue();
                    assertThat(tagRepository.count()).isEqualTo(2);
                    assertThat(postTagRepository.countByPostEntity_Title(title)).isEqualTo(2);
                });

        // as redis will take a short moment to be populated due to async nature
        await().atMost(Duration.ofSeconds(45))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    PostRedis value = postRedisRepository.findById(postId.get()).orElse(null);
                    assertThat(value).isNotNull();
                    assertThat(value.getContent()).isEqualTo("Updated content before delete");
                });

        // 3) Delete the post
        mockMvcTester
                .delete()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts/{postId}", postId.get())
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.NO_CONTENT);

        assertThat(redisTemplate.hasKey("deleted:" + DeletionMarkerHandler.POST + ":" + postId.get()))
                .isTrue();

        // 4) Subsequent GET should return 404 immediately due to synchronous cache invalidation and tombstone marker
        mockMvcTester
                .get()
                .uri("/api/posts/{postId}", postId.get())
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.NOT_FOUND)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);

        // Wait for asynchronous tombstone processing to complete: DB row removed, post-tag relations cleared, and redis
        // cacheKey removed
        await().atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    scheduledBatchProcessors.forEach(ScheduledBatchProcessor::processBatch);
                    assertThat(postRepository.existsByPostRefId(postId.get())).isFalse();
                    assertThat(postTagRepository.countByPostEntity_Title(title)).isEqualTo(0);
                });

        // Ensure tags themselves are still present (should be 2)
        assertThat(tagRepository.count()).isEqualTo(2);

        // Also assert local cache and redis no longer have the cacheKey
        assertThat(localCache.getIfPresent(cacheKey)).isNull();
        assertThat(postRedisRepository.existsById(postId.get())).isFalse();
    }

    /**
     * Verifies duplicate post identifiers produce a conflict response.
     */
    @Test
    @DisplayName("Should reject duplicate post creation with same postId")
    void testShouldRejectDuplicatePost() {
        Long duplicatePostId = IdGenerator.generateLong();

        // Create initial post
        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "First Post",
                            "content": "Initial content",
                            "email": "author@example.com",
                            "published": true,
                            "details": {
                                "detailsKey": "key1",
                                "createdBy": "user1"
                            }
                        }
                        """.formatted(duplicatePostId))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CREATED);

        // Attempt to create duplicate post
        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "Duplicate Post",
                            "content": "Duplicate content",
                            "email": "author@example.com",
                            "published": true,
                            "details": {
                                "detailsKey": "key1",
                                "createdBy": "user1"
                            }
                        }
                        """.formatted(duplicatePostId))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CONFLICT)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    /** Verifies a deletion marker prevents a delayed update from recreating a deleted Redis view. */
    @Test
    @DisplayName("Should prevent create or update after delete due to deletion marker")
    void shouldPreventCreateOrUpdateAfterDelete() {
        Long postId = IdGenerator.generateLong();

        // 1. Create a post
        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "Post Before Delete",
                            "content": "Initial content",
                            "email": "author@example.com",
                            "published": true,
                            "details": {
                                "detailsKey": "key1",
                                "createdBy": "user1"
                            }
                        }
                        """.formatted(postId))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CREATED);

        // Ensure it is in Redis
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(postRedisRepository.existsById(postId)).isTrue();
        });

        // 2. Delete it
        mockMvcTester
                .delete()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts/{postId}", postId)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.NO_CONTENT);

        assertThat(redisTemplate.hasKey("deleted:" + DeletionMarkerHandler.POST + ":" + postId))
                .isTrue();

        // 3. Update the post (simulating an out-of-order Kafka message or a concurrent update)
        mockMvcTester
                .put()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts/{postId}", postId)
                .content("""
                        {
                            "postId": %d,
                            "title": "Post After Delete",
                            "content": "Updated content",
                            "email": "author@example.com",
                            "published": true,
                            "details": {
                                "detailsKey": "key1",
                                "createdBy": "user1"
                            }
                        }
                        """.formatted(postId))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.OK);

        // 4. Process the batch (which would include the update)
        scheduledBatchProcessors.forEach(ScheduledBatchProcessor::processBatch);

        // 5. Assert the entity remains absent from Redis
        assertThat(postRedisRepository.existsById(postId)).isFalse();
    }

    /**
     * Verifies that a second post with the same title and author (but a different
     * postId) is synchronously rejected with 409 Conflict due to the title-per-author
     * Redis reservation added in Task 3.
     */
    @Test
    @DisplayName("Should reject second post with same title and author even when postId differs")
    void testShouldRejectDuplicateTitleForSameAuthor() {
        String title = "My Unique Title";
        String authorEmail = "title-author@example.com";
        Long postId1 = IdGenerator.generateLong();
        Long postId2 = IdGenerator.generateLong();

        // First post – should succeed
        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "%s",
                            "content": "First post content",
                            "email": "%s",
                            "published": false,
                            "details": {
                                "detailsKey": "key1",
                                "createdBy": "user1"
                            }
                        }
                        """.formatted(postId1, title, authorEmail))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CREATED);

        // Second post with different postId but same title + author – must be rejected
        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "%s",
                            "content": "Second post content",
                            "email": "%s",
                            "published": false,
                            "details": {
                                "detailsKey": "key2",
                                "createdBy": "user2"
                            }
                        }
                        """.formatted(postId2, title, authorEmail))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CONFLICT)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    @DisplayName("Pre-set ID reservation rejects create with 409 and leaves title reservation unset")
    void shouldRejectCreateWhenPostIdReservedAndNotLeaveTitleReserved() {
        Long postId = IdGenerator.generateLong();
        String title = "Title When Id Is Reserved";
        String email = "author-preset-id@example.com";
        String titleReservationKey = "reservation:post:author:" + email + ":title:" + title;
        String idReservationKey = "reservation:post:" + postId;

        // Pre-set post ID reservation
        redisTemplate.opsForValue().set(idReservationKey, "1", Duration.ofMinutes(5));

        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "%s",
                            "content": "Content",
                            "email": "%s",
                            "published": false,
                            "details": {
                                "detailsKey": "key3",
                                "createdBy": "user3"
                            }
                        }
                        """.formatted(postId, title, email))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CONFLICT)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.detail")
                .asString()
                .isEqualTo("Post already exists with id: " + postId);

        // Verify title reservation was NOT set
        assertThat(redisTemplate.hasKey(titleReservationKey)).isFalse();
    }

    @Test
    @DisplayName("Pre-set title and ID reservations returns title conflict precedence")
    void shouldReturnTitleConflictPrecedenceWhenBothReserved() {
        Long postId = IdGenerator.generateLong();
        String title = "Pre-reserved Title";
        String email = "author-both-reserved@example.com";
        String titleReservationKey = "reservation:post:author:" + email + ":title:" + title;
        String idReservationKey = "reservation:post:" + postId;

        // Pre-set both reservation keys
        redisTemplate.opsForValue().set(titleReservationKey, "1", Duration.ofMinutes(5));
        redisTemplate.opsForValue().set(idReservationKey, "1", Duration.ofMinutes(5));

        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "%s",
                            "content": "Content",
                            "email": "%s",
                            "published": false,
                            "details": {
                                "detailsKey": "key3",
                                "createdBy": "user3"
                            }
                        }
                        """.formatted(postId, title, email))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CONFLICT)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.detail")
                .asString()
                .isEqualTo("Post already exists with title: " + title + " for author: " + email);
    }

    @Test
    @DisplayName("Successful post creation sets both reservation keys with TTL at most 300 seconds")
    void shouldSetBothReservationsWithTtlOnSuccessfulCreate() {
        Long postId = IdGenerator.generateLong();
        String title = "TTL Verification Title";
        String email = "author-ttl@example.com";
        String titleReservationKey = "reservation:post:author:" + email + ":title:" + title;
        String idReservationKey = "reservation:post:" + postId;

        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "%s",
                            "content": "Content",
                            "email": "%s",
                            "published": false,
                            "details": {
                                "detailsKey": "key3",
                                "createdBy": "user3"
                            }
                        }
                        """.formatted(postId, title, email))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CREATED);

        // Assert both keys exist
        assertThat(redisTemplate.hasKey(titleReservationKey)).isTrue();
        assertThat(redisTemplate.hasKey(idReservationKey)).isTrue();

        Long titleTtl = redisTemplate.getExpire(titleReservationKey);
        Long idTtl = redisTemplate.getExpire(idReservationKey);

        assertThat(titleTtl).isNotNull().isGreaterThan(0L).isLessThanOrEqualTo(300L);
        assertThat(idTtl).isNotNull().isGreaterThan(0L).isLessThanOrEqualTo(300L);
    }

    @Test
    @DisplayName("Warm cache GET returns identical PostProjection and application/json from local cache")
    void shouldReturnCachedJsonObjectOnWarmCacheGet() throws UnsupportedEncodingException {
        Long postId = IdGenerator.generateLong();
        String title = "Warm Cache Title";
        String email = "warmcache@example.com";

        // Create a post
        mockMvcTester
                .post()
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .uri("/api/posts")
                .content("""
                        {
                            "postId": %d,
                            "title": "%s",
                            "content": "Warm cache post content",
                            "email": "%s",
                            "published": true,
                            "details": {
                                "detailsKey": "warmKey",
                                "createdBy": "warmUser"
                            }
                        }
                        """.formatted(postId, title, email))
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .assertThat()
                .hasStatus(HttpStatus.CREATED);

        // Wait for persistence in Redis
        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(
                        () -> assertThat(postRedisRepository.findById(postId)).isPresent());

        // Perform first GET - populates local cache
        MvcTestResult firstResult =
                mockMvcTester.get().uri("/api/posts/{postId}", postId).exchange();

        assertThat(firstResult).hasStatus(HttpStatus.OK).hasContentType(MediaType.APPLICATION_JSON);

        String firstBody = firstResult.getResponse().getContentAsString();
        assertThat(firstBody).isNotBlank();

        // Verify that localCache holds the JSON string
        String cachedJson = localCache.getIfPresent(String.valueOf(postId));
        assertThat(cachedJson).isNotNull().isEqualTo(firstBody);

        // Perform second GET (hits warm cache)
        MvcTestResult secondResult =
                mockMvcTester.get().uri("/api/posts/{postId}", postId).exchange();

        assertThat(secondResult).hasStatus(HttpStatus.OK).hasContentType(MediaType.APPLICATION_JSON);

        String secondBody = secondResult.getResponse().getContentAsString();

        // Assert successful conversion of the second body to PostProjection (confirming an object response, not
        // double-encoded string)
        secondResult.assertThat().bodyJson().convertTo(PostProjection.class).satisfies(projection -> {
            assertThat(projection.postId()).isEqualTo(postId);
            assertThat(projection.title()).isEqualTo(title);
            assertThat(projection.content()).isEqualTo("Warm cache post content");
            assertThat(projection.authorEmail()).isEqualTo(email);
            assertThat(projection.published()).isTrue();
        });

        // Assert equivalence with the first response body
        assertThat(secondBody).isEqualTo(firstBody);
    }
}
