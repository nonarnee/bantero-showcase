package com.bantero.comment;

import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.bantero.support.DatabaseTest;
import com.bantero.support.SqlRecorder;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * 삭제의 락 영향과 등록·삭제 경쟁(RT-22 삭제 방향, RT-34, 계약 §3.4). 직접 쓴 SQL 로 락 대역을 만들지 않고, <b>실제 서비스 메서드를 외부
 * 트랜잭션 안에서 호출</b>해 그 락이 유지된 채 다른 요청을 보낸다(서비스의 {@code @Transactional} 은 외부 트랜잭션에 합류한다).
 * 대기는 {@code pg_stat_activity} 의 쿼리 텍스트로 "의도한 문장이 락에서 기다리는지" 확인한 뒤 락을 푼다(sleep 으로 순서를 가정하지 않는다).
 */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1")
class CommentDeleteConcurrencyTest extends DatabaseTest {

    @Autowired MockMvc mvc;
    @Autowired DataSource dataSource;
    @Autowired ObjectMapper json;
    @Autowired CommentDeleteService deleteService;
    @Autowired CommentCreateService createService;

    private final ExecutorService pool = Executors.newFixedThreadPool(10);

    @BeforeEach
    void seed() {
        db.baseline();
        SqlRecorder.clear();
    }

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
    }

    /** 외부 트랜잭션이 action 의 락을 쥔 채 release() 까지 열려 있다. */
    private final class Hold {
        private final CountDownLatch held = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final java.util.concurrent.atomic.AtomicReference<Throwable> actionError = new java.util.concurrent.atomic.AtomicReference<>();
        private final Future<Void> done;

        Hold(Runnable action) throws Exception {
            done = pool.submit(() -> {
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    try {
                        action.run();
                    } catch (RuntimeException | Error e) {
                        actionError.set(e);
                        throw e; // 롤백
                    } finally {
                        held.countDown();
                    }
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("락을 쥔 외부 트랜잭션이 중단됐어요(롤백).", e);
                    }
                });
                return null;
            });
            assertThat(held.await(15, TimeUnit.SECONDS)).isTrue();
            if (actionError.get() != null) {
                throw new AssertionError("락을 쥐는 서비스 호출이 실패했어요.", actionError.get());
            }
        }

        void release() throws Exception {
            release.countDown();
            done.get(30, TimeUnit.SECONDS);
        }
    }

    private Future<MvcResult> submitDelete(UUID id) {
        return pool.submit(() -> mvc.perform(delete("/api/v1/comments/" + id)).andReturn());
    }

    private MvcResult postReply(UUID key, String text, UUID replyTo) throws Exception {
        String body = "{\"body\":\"" + text + "\",\"replyToCommentId\":" + (replyTo == null ? "null" : "\"" + replyTo + "\"") + "}";
        return mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments").header("Idempotency-Key", key.toString())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    private Future<MvcResult> submitReply(UUID key, String text, UUID replyTo) {
        return pool.submit(() -> postReply(key, text, replyTo));
    }

    /** 락에서 기다리는 세션 중 쿼리 텍스트에 fragment 가 든 것이 나타날 때까지. */
    private void awaitBlocked(String fragment) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            Long n = jdbc.sql("""
                    select count(*) from pg_stat_activity
                    where wait_event_type = 'Lock' and datname = current_database() and query ilike :q
                    """).param("q", "%" + fragment + "%").query(Long.class).single();
            if (n > 0) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("'" + fragment + "' 문장이 락에서 대기하는 모습이 나타나지 않았어요.");
    }

    private UUID parent() {
        return db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "부모", "ACTIVE", OffsetDateTime.now().minusMinutes(1), null, null);
    }

    private UUID child(UUID parent) {
        return db.comment(UUID.randomUUID(), POST_1, HUMAN, parent, parent, "자식", "ACTIVE", OffsetDateTime.now().minusSeconds(30), null, null);
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private String status(UUID id) {
        return jdbc.sql("select status from comments where id = :id").param("id", id).query(String.class).single();
    }

    @Test
    @DisplayName("락 모드: 삭제 UPDATE 는 FOR NO KEY UPDATE 다 — 자식 INSERT 의 FK 검사(KEY SHARE)는 막지 않고, 답글의 FOR SHARE 는 막는다")
    void deleteHoldsNoKeyUpdateLock() throws Exception {
        UUID parent = parent();
        Hold hold = new Hold(() -> deleteService.delete(HUMAN, parent));
        try (Connection c = dataSource.getConnection()) {
            try (var st = c.prepareStatement("select 1 from comments where id = ? for key share nowait")) {
                st.setObject(1, parent);
                assertThat(st.executeQuery().next()).as("FOR KEY SHARE 는 삭제와 충돌하지 않는다").isTrue();
            }
            try (var st = c.prepareStatement("select 1 from comments where id = ? for share nowait")) {
                st.setObject(1, parent);
                assertThatThrownBy(st::executeQuery).isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).as("FOR SHARE 는 직렬화되어야 한다(lock_not_available)").isEqualTo("55P03"));
            }
            // 보류 중인 삭제가 있어도 자식 INSERT(FK 검사)는 대기 없이 통과한다.
            try (var st = c.createStatement()) {
                st.execute("set lock_timeout = '2s'");
            }
            try (var st = c.prepareStatement("""
                    insert into comments(id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at)
                    values (?, ?, ?, ?, ?, '자식', 'ACTIVE', clock_timestamp())
                    """)) {
                st.setObject(1, UUID.randomUUID());
                st.setObject(2, POST_1);
                st.setObject(3, HUMAN);
                st.setObject(4, parent);
                st.setObject(5, parent);
                assertThat(st.executeUpdate()).isEqualTo(1);
            } finally {
                // 풀로 돌아가는 연결에 설정이 남지 않게 한다(다른 테스트의 락 대기가 2초에 끊기지 않도록).
                try (var st = c.createStatement()) {
                    st.execute("reset lock_timeout");
                }
            }
        } finally {
            hold.release();
        }
        assertThat(status(parent)).isEqualTo("DELETED");
    }

    @Test
    @DisplayName("락 모드: 답글 삭제는 부모를 잠그지 않는다(부모에 FOR UPDATE NOWAIT 가 통과)")
    void deletingReplyDoesNotLockParent() throws Exception {
        UUID parent = parent();
        UUID child = child(parent);
        Hold hold = new Hold(() -> deleteService.delete(HUMAN, child));
        try (Connection c = dataSource.getConnection(); var st = c.prepareStatement("select 1 from comments where id = ? for update nowait")) {
            st.setObject(1, parent);
            assertThat(st.executeQuery().next()).isTrue();
        } finally {
            hold.release();
        }
    }

    @Test
    @DisplayName("RT-22 삭제 먼저: 삭제가 커밋되기 전에 시작한 답글은 FOR SHARE 에서 대기하다 409 REPLY_TARGET_DELETED, 자식·키 행 없음")
    void deleteFirstThenReply() throws Exception {
        UUID parent = parent();
        Hold hold = new Hold(() -> deleteService.delete(HUMAN, parent));
        Future<MvcResult> reply = submitReply(UUID.randomUUID(), "답글", parent);
        awaitBlocked("for share");
        assertThat(reply.isDone()).isFalse();
        hold.release();
        MvcResult r = reply.get(30, TimeUnit.SECONDS);
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(json.readTree(r.getResponse().getContentAsString()).path("error").path("code").asString()).isEqualTo("REPLY_TARGET_DELETED");
        assertThat(count("select count(*) from comments")).isEqualTo(1);
        assertThat(count("select count(*) from idempotency_requests")).isZero();
    }

    @Test
    @DisplayName("RT-22 답글 먼저: 답글이 부모를 잠근 동안 시작한 삭제는 대기하다 통과(204)하고, 답글(자식)은 유지된다")
    void replyFirstThenDelete() throws Exception {
        UUID parent = parent();
        Hold hold = new Hold(() -> createService.create(HUMAN, POST_1, UUID.randomUUID(), CommentBody.parse("답글"), parent));
        Future<MvcResult> del = submitDelete(parent);
        awaitBlocked("update comments set status");
        assertThat(del.isDone()).isFalse();
        hold.release();
        assertThat(del.get(30, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(204);
        assertThat(status(parent)).isEqualTo("DELETED");
        assertThat(count("select count(*) from comments where reply_to_comment_id is not null and status = 'ACTIVE'")).isEqualTo(1);
    }

    @Test
    @DisplayName("동시 이중 삭제: 진 쪽도 204, deleted_at 은 첫 삭제 값 그대로, 진 쪽은 UPDATE 0행 뒤 진단 경로를 탄다")
    void concurrentDoubleDelete() throws Exception {
        UUID id = parent();
        Hold hold = new Hold(() -> deleteService.delete(HUMAN, id));
        SqlRecorder.clear();
        Future<MvcResult> second = submitDelete(id);
        awaitBlocked("update comments set status");
        hold.release();
        assertThat(second.get(30, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(204);
        assertThat(SqlRecorder.statements()).anyMatch(s -> s.toLowerCase().contains("from comments c join actors a"));
        java.time.Instant first = jdbc.sql("select deleted_at from comments where id = :id").param("id", id)
                .query((rs, n) -> rs.getObject(1, OffsetDateTime.class).toInstant()).single();
        assertThat(mvc.perform(delete("/api/v1/comments/" + id)).andReturn().getResponse().getStatus()).isEqualTo(204);
        java.time.Instant afterThird = jdbc.sql("select deleted_at from comments where id = :id").param("id", id)
                .query((rs, n) -> rs.getObject(1, OffsetDateTime.class).toInstant()).single();
        assertThat(afterThird).isEqualTo(first);
    }

    @Test
    @DisplayName("삭제 vs 같은 키 재생: 보류 중인 삭제는 idempotency_requests 를 잡지 않아 재생이 대기 없이 200(ACTIVE), 커밋 뒤에는 DELETED")
    void deleteDoesNotBlockReplay() throws Exception {
        UUID key = UUID.randomUUID();
        MvcResult created = postReply(key, "원댓글", null);
        assertThat(created.getResponse().getStatus()).isEqualTo(201);
        UUID id = UUID.fromString(json.readTree(created.getResponse().getContentAsString()).path("comment").path("id").asString());
        Hold hold = new Hold(() -> deleteService.delete(HUMAN, id));
        MvcResult replayDuring = submitReply(key, "원댓글", null).get(5, TimeUnit.SECONDS); // 막히면 TimeoutException
        assertThat(replayDuring.getResponse().getStatus()).isEqualTo(200);
        assertThat(json.readTree(replayDuring.getResponse().getContentAsString()).path("comment").path("status").asString()).isEqualTo("ACTIVE");
        hold.release();
        MvcResult replayAfter = postReply(key, "원댓글", null);
        assertThat(replayAfter.getResponse().getStatus()).isEqualTo(200);
        assertThat(json.readTree(replayAfter.getResponse().getContentAsString()).path("comment").path("status").asString()).isEqualTo("DELETED");
    }

    @Test
    @DisplayName("RT-34 반복: 새 키 답글·같은 키 재전송·부모 삭제·반복 삭제를 동시에 40라운드 — 교착·500 없음, 409 는 REPLY_TARGET_DELETED 뿐, 응답과 행 수 일치")
    void stressNoDeadlock() throws Exception {
        for (int round = 0; round < 40; round++) {
            UUID parent = parent();
            UUID sharedKey = UUID.randomUUID();
            CountDownLatch go = new CountDownLatch(1);
            List<Future<MvcResult>> replies = new ArrayList<>();
            List<Future<MvcResult>> deletes = new ArrayList<>();
            replies.add(startWhen(go, () -> postReply(UUID.randomUUID(), "a", parent)));
            replies.add(startWhen(go, () -> postReply(UUID.randomUUID(), "b", parent)));
            replies.add(startWhen(go, () -> postReply(sharedKey, "c", parent)));
            replies.add(startWhen(go, () -> postReply(sharedKey, "c", parent)));
            deletes.add(startWhen(go, () -> mvc.perform(delete("/api/v1/comments/" + parent)).andReturn()));
            deletes.add(startWhen(go, () -> mvc.perform(delete("/api/v1/comments/" + parent)).andReturn()));
            go.countDown();

            Set<String> createdIds = new HashSet<>();
            for (Future<MvcResult> f : replies) {
                MvcResult r = await(f, round);
                int status = r.getResponse().getStatus();
                assertThat(status).as("라운드 %d 답글 응답", round).isIn(201, 200, 409);
                if (status == 409) {
                    assertThat(json.readTree(r.getResponse().getContentAsString()).path("error").path("code").asString())
                            .as("라운드 %d: 이 시나리오의 409 는 삭제된 부모뿐이다(같은 키·같은 본문은 충돌이 아니라 재생)", round).isEqualTo("REPLY_TARGET_DELETED");
                } else {
                    createdIds.add(json.readTree(r.getResponse().getContentAsString()).path("comment").path("id").asString());
                }
            }
            for (Future<MvcResult> f : deletes) {
                assertThat(await(f, round).getResponse().getStatus()).as("라운드 %d 삭제 응답", round).isEqualTo(204);
            }
            assertThat(count("select count(*) from comments where reply_to_comment_id = '" + parent + "'"))
                    .as("라운드 %d: 2xx 로 돌려준 서로 다른 댓글 수 = 저장된 자식 수", round).isEqualTo(createdIds.size());
            assertThat(status(parent)).isEqualTo("DELETED");
        }
    }

    private Future<MvcResult> startWhen(CountDownLatch go, java.util.concurrent.Callable<MvcResult> call) {
        return pool.submit(() -> {
            go.await();
            return call.call();
        });
    }

    private MvcResult await(Future<MvcResult> f, int round) throws Exception {
        try {
            return f.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException | ExecutionException e) {
            throw new AssertionError("라운드 " + round + " 에서 요청이 끝나지 않았거나 실패했어요(교착 의심): " + e, e);
        }
    }

    @Test
    @DisplayName("삭제 서비스의 트랜잭션 격리 수준은 read committed 다(UPDATE 0행 → 진단 → 재시도 논증의 전제)")
    void deleteRunsAtReadCommitted() {
        String level = new TransactionTemplate(transactionManager)
                .execute(status -> jdbc.sql("show transaction_isolation").query(String.class).single());
        assertThat(level).isEqualTo("read committed");
    }
}
