package com.bantero.comment;

import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.bantero.idempotency.RequestHash;
import com.bantero.support.DatabaseTest;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * 다중 트랜잭션 시험(RT-20·21·22 등록 측, 계약 §4·§3.4). 다른 연결이 잡은 락 때문에 API 요청이 실제로 대기하는 것을
 * {@code pg_stat_activity} 로 확인한 뒤 락을 풀어 결과를 단언한다(sleep 으로 순서를 가정하지 않는다).
 */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1")
class CommentCreateConcurrencyTest extends DatabaseTest {

    @Autowired MockMvc mvc;
    @Autowired DataSource dataSource;
    @Autowired ObjectMapper json;

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @BeforeEach
    void seed() {
        db.baseline();
    }

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
    }

    private Future<MvcResult> submit(UUID key, String text, UUID replyTo) {
        String body = "{\"body\":\"" + text + "\",\"replyToCommentId\":" + (replyTo == null ? "null" : "\"" + replyTo + "\"") + "}";
        return pool.submit(() -> mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments").header("Idempotency-Key", key.toString())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn());
    }

    /** 다른 연결의 락 때문에 대기 중인 세션이 생길 때까지 기다린다. */
    private void awaitLockWaiter() throws Exception {
        awaitLockWaiters(1);
    }

    private void awaitLockWaiters(int expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            Long waiting = jdbc.sql("select count(*) from pg_stat_activity where wait_event_type = 'Lock' and datname = current_database()")
                    .query(Long.class).single();
            if (waiting >= expected) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("락 대기 세션 " + expected + "개가 나타나지 않았어요.");
    }

    private long count(String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }

    @Test
    @DisplayName("RT-20: 같은 키 동시 요청 — 라운드마다 정확히 한 번 만들어지고(201 하나, 200 하나) 같은 댓글을 돌려준다")
    void sameKeyConcurrently() throws Exception {
        for (int round = 0; round < 15; round++) {
            UUID key = UUID.randomUUID();
            CountDownLatch go = new CountDownLatch(1);
            List<Future<MvcResult>> calls = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                calls.add(pool.submit(() -> {
                    go.await();
                    return mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments").header("Idempotency-Key", key.toString())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"동시\"}")).andReturn();
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (Future<MvcResult> f : calls) {
                MvcResult r = f.get(30, TimeUnit.SECONDS);
                statuses.add(r.getResponse().getStatus());
                ids.add(json.readTree(r.getResponse().getContentAsString()).path("comment").path("id").asString());
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 200);
            assertThat(ids.get(0)).isEqualTo(ids.get(1));
        }
        assertThat(count("comments")).isEqualTo(15);
        assertThat(count("idempotency_requests")).isEqualTo(15);
    }

    @Test
    @DisplayName("RT-21: 선점자가 롤백하면 대기하던 같은 키 요청이 선점해 새로 만든다(201)")
    void followerSucceedsAfterPreemptorRollsBack() throws Exception {
        UUID key = UUID.randomUUID();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.prepareStatement("insert into idempotency_requests(actor_id, key, request_hash, comment_id) values (?, ?, ?, ?)")) {
                st.setObject(1, HUMAN);
                st.setObject(2, key);
                st.setBytes(3, new byte[32]);
                st.setObject(4, UUID.randomUUID());
                st.executeUpdate();
            }
            Future<MvcResult> follower = submit(key, "후발", null);
            awaitLockWaiter();
            assertThat(follower.isDone()).isFalse();
            holder.rollback();
            MvcResult r = follower.get(30, TimeUnit.SECONDS);
            assertThat(r.getResponse().getStatus()).isEqualTo(201);
        }
        assertThat(count("comments")).isEqualTo(1);
        assertThat(count("idempotency_requests")).isEqualTo(1);
    }

    @Test
    @DisplayName("RT-20: 선점자가 커밋하면 대기하던 같은 키 요청은 재검증 없이 그 댓글을 돌려준다(200), 해시가 다르면 409")
    void followerReplaysAfterPreemptorCommits() throws Exception {
        UUID key = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID committed = UUID.randomUUID();
        Future<MvcResult> follower;
        Future<MvcResult> conflicting;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.prepareStatement("insert into comments(id, post_id, author_id, body, status, created_at) values (?, ?, ?, '선점', 'ACTIVE', clock_timestamp())")) {
                st.setObject(1, committed);
                st.setObject(2, POST_1);
                st.setObject(3, HUMAN);
                st.executeUpdate();
            }
            try (var st = holder.prepareStatement("insert into idempotency_requests(actor_id, key, request_hash, comment_id) values (?, ?, ?, ?)")) {
                st.setObject(1, HUMAN);
                st.setObject(2, key);
                st.setBytes(3, RequestHash.ofComment(POST_1, CommentBody.parse("선점"), null));
                st.setObject(4, committed);
                st.executeUpdate();
            }
            follower = submit(key, "선점", null);
            conflicting = submit(key, "다른 본문", null);
            awaitLockWaiters(2); // 두 요청 모두 선점자 뒤에서 대기 중임을 확인한 뒤 커밋한다
            holder.commit();
        }
        MvcResult replay = follower.get(30, TimeUnit.SECONDS);
        assertThat(replay.getResponse().getStatus()).isEqualTo(200);
        assertThat(json.readTree(replay.getResponse().getContentAsString()).path("comment").path("id").asString()).isEqualTo(committed.toString());
        assertThat(conflicting.get(30, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(409);
        assertThat(count("comments")).isEqualTo(1);
    }

    @Test
    @DisplayName("RT-22(등록 측): 삭제가 커밋되기 전에 시작한 답글은 FOR SHARE 에서 대기하다 삭제가 커밋되면 409 이고, 삭제된 부모 아래 답글이 생기지 않는다")
    void replyWaitsForParentDeletion() throws Exception {
        UUID parent = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "부모", "ACTIVE", java.time.OffsetDateTime.now().minusMinutes(1), null, null);
        Future<MvcResult> reply;
        try (Connection deleter = dataSource.getConnection()) {
            deleter.setAutoCommit(false);
            try (var st = deleter.prepareStatement("update comments set status = 'DELETED', body = null, deleted_at = clock_timestamp() where id = ? and status = 'ACTIVE'")) {
                st.setObject(1, parent);
                assertThat(st.executeUpdate()).isEqualTo(1);
            }
            reply = submit(UUID.randomUUID(), "답글", parent);
            awaitLockWaiter();
            assertThat(reply.isDone()).isFalse();
            deleter.commit();
        }
        MvcResult r = reply.get(30, TimeUnit.SECONDS);
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(json.readTree(r.getResponse().getContentAsString()).path("error").path("code").asString()).isEqualTo("REPLY_TARGET_DELETED");
        assertThat(count("comments")).isEqualTo(1);
        assertThat(count("idempotency_requests")).isZero();
    }

    @Test
    @DisplayName("서비스 트랜잭션의 격리 수준은 read committed 다(ON CONFLICT 뒤 후발자가 선점자의 커밋을 보는 전제)")
    void transactionsRunAtReadCommitted() {
        String level = new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                .execute(status -> jdbc.sql("show transaction_isolation").query(String.class).single());
        assertThat(level).isEqualTo("read committed");
    }
}
