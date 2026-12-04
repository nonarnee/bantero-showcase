package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.HeldTransaction.GRANTED;
import static com.bantero.support.HeldTransaction.LOCK_NOT_AVAILABLE;
import static com.bantero.support.HeldTransaction.awaitBlocked;
import static com.bantero.support.HeldTransaction.probe;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.comment.CommentBody;
import com.bantero.comment.CommentCreateService;
import com.bantero.comment.CommentDeleteService;
import com.bantero.support.HeldTransaction;
import com.bantero.support.Stage3CandidateDatabaseTest;
import java.time.OffsetDateTime;
import java.util.UUID;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * RT-38 (일부, 계약 stage3-api-db.md §2.1 의 T6-1~T6-4). D4 `comments.generated_by_job_id UNIQUE` 후보 스키마 위에서 락 모드를 확인한다.
 * 삭제·등록은 실제 서비스 메서드를 외부 트랜잭션 안에서 호출해 그 락이 유지된 채 다른 연결로 NOWAIT 탐침을 보낸다.
 * 완료 트랜잭션은 워커·완료 서비스가 아직 없으므로 계약 §3.1.5 의 "완료 순서"를 SQL 로 그대로 재현한다(구현 검증이 아니라 설계 전제의 확인이다).
 * 결과가 설계와 다르면 기대를 고치지 말고 CEO 에 보고한다(D4 조건부 승인 조건).
 */
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1")
class D4LockModeTest extends Stage3CandidateDatabaseTest {

    @Autowired DataSource dataSource;
    @Autowired CommentDeleteService deleteService;
    @Autowired CommentCreateService createService;

    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    @BeforeEach
    void seed() {
        db.baseline();
    }

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
    }

    private HeldTransaction hold(Runnable action) throws Exception {
        return new HeldTransaction(transactionManager, pool, action);
    }

    private UUID humanRoot() {
        return db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "부모", "ACTIVE", OffsetDateTime.now().minusMinutes(2), null, null);
    }

    /** 나사(AI) 원댓글 R, 그 아래 사람 답글 T(트리거). */
    private record Convo(UUID root, UUID trigger) {}

    private Convo thread() {
        UUID root = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "나사 댓글", "ACTIVE", OffsetDateTime.now().minusMinutes(2), null, null);
        UUID trigger = db.comment(UUID.randomUUID(), POST_1, HUMAN, root, root, "사람 답글", "ACTIVE", OffsetDateTime.now().minusMinutes(1), null, null);
        return new Convo(root, trigger);
    }

    private UUID job(UUID trigger, String status) {
        UUID id = UUID.randomUUID();
        boolean running = status.equals("RUNNING");
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, lease_until, next_attempt_at, reserved_budget_date, created_at, updated_at)
                values (:id, :agent, :trigger, :status, :attempt, :lease, now(), :reserved, now(), now())
                """)
                .param("id", id).param("agent", AI).param("trigger", trigger).param("status", status)
                .param("attempt", running ? 1 : 0)
                .param("lease", running ? OffsetDateTime.now().plusSeconds(90) : null)
                .param("reserved", status.equals("QUEUED") ? java.time.LocalDate.now() : null)
                .update();
        return id;
    }

    /** AI 결과 댓글: 같은 스레드(root=R)에서 트리거에 답한다. */
    private void insertResultComment(Convo t, UUID jobId) {
        jdbc.sql("""
                insert into comments(id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at, generated_by_job_id)
                values (:id, :post, :author, :root, :replyTo, 'AI 답글', 'ACTIVE', clock_timestamp(), :job)
                """)
                .param("id", UUID.randomUUID()).param("post", POST_1).param("author", AI)
                .param("root", t.root()).param("replyTo", t.trigger()).param("job", jobId).update();
    }

    @Test
    @DisplayName("전제: 이 컨텍스트는 V1 + 후보 V2 가 적용된 스키마다(후보 컬럼이 있다)")
    void candidateSchemaIsApplied() {
        Long n = jdbc.sql("select count(*) from information_schema.columns where table_name = 'comments' and column_name = 'generated_by_job_id'")
                .query(Long.class).single();
        assertThat(n).isEqualTo(1);
    }

    @Test
    @DisplayName("T6-1: 후보 스키마에서도 삭제 UPDATE 는 FOR NO KEY UPDATE — KEY SHARE 는 통과, SHARE·NO KEY UPDATE·UPDATE 는 충돌(55P03)")
    void t6_1_deleteLockModeUnchanged() throws Exception {
        UUID parent = humanRoot();
        try (HeldTransaction hold = hold(() -> deleteService.delete(HUMAN, parent))) {
            assertThat(probe(dataSource, "comments", parent, "key share")).as("FOR KEY SHARE").isEqualTo(GRANTED);
            assertThat(probe(dataSource, "comments", parent, "share")).as("FOR SHARE").isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probe(dataSource, "comments", parent, "no key update")).as("FOR NO KEY UPDATE").isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probe(dataSource, "comments", parent, "update")).as("FOR UPDATE").isEqualTo(LOCK_NOT_AVAILABLE);
        }
    }

    @Test
    @DisplayName("T6-2: 트리거 삭제가 작업 행을 잠그지 않는다(작업이 트리거를 참조해도 작업 행에 FOR UPDATE NOWAIT 가 통과)")
    void t6_2_triggerDeleteDoesNotLockJobRow() throws Exception {
        Convo t = thread();
        UUID job = job(t.trigger(), "QUEUED");
        try (HeldTransaction hold = hold(() -> deleteService.delete(HUMAN, t.trigger()))) {
            assertThat(probe(dataSource, "comments", t.trigger(), "no key update")).as("삭제가 트리거를 잡고 있음(대조)").isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probe(dataSource, "ai_reply_jobs", job, "update")).as("작업 행 FOR UPDATE").isEqualTo(GRANTED);
        }
    }

    @Test
    @DisplayName("T6-3: 등록의 부모 FOR SHARE 는 후보 스키마에서도 삭제를 대기시킨다(RT-22 답글 먼저와 같은 구조), 커밋 뒤 삭제가 통과하고 답글은 유지된다")
    void t6_3_lockParentStillSerializesDelete() throws Exception {
        UUID parent = humanRoot();
        Future<?> delete;
        try (HeldTransaction hold = hold(() -> createService.create(HUMAN, POST_1, UUID.randomUUID(), CommentBody.parse("답글"), parent))) {
            delete = pool.submit(() -> deleteService.delete(HUMAN, parent));
            awaitBlocked(jdbc, "update comments set status");
            assertThat(delete.isDone()).as("부모를 잠근 등록이 끝나기 전에는 삭제가 대기한다").isFalse();
        }
        delete.get(30, TimeUnit.SECONDS);
        assertThat(jdbc.sql("select status from comments where id = :id").param("id", parent).query(String.class).single()).isEqualTo("DELETED");
        assertThat(jdbc.sql("select count(*) from comments where reply_to_comment_id = :id and status = 'ACTIVE'").param("id", parent).query(Long.class).single())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("T6-4a: 완료 트랜잭션 순서(트리거 FOR SHARE → 작업 UPDATE → AI 댓글 INSERT)를 쥐는 동안 작업 행은 KEY SHARE 만 통과하고 NO KEY UPDATE 는 충돌, 트리거 삭제(NO KEY UPDATE)는 대기해야 한다")
    void t6_4a_completionOrderLocks() throws Exception {
        Convo t = thread();
        UUID job = job(t.trigger(), "RUNNING");
        try (HeldTransaction hold = hold(() -> {
            jdbc.sql("select c.status from comments c where c.id = :t for share of c").param("t", t.trigger()).query(String.class).single();
            int updated = jdbc.sql("update ai_reply_jobs set status = 'SUCCEEDED', lease_until = null, updated_at = now() where id = :j and status = 'RUNNING' and attempt_count = 1")
                    .param("j", job).update();
            assertThat(updated).as("fencing 조건으로 갱신").isEqualTo(1);
            insertResultComment(t, job);
        })) {
            assertThat(probe(dataSource, "ai_reply_jobs", job, "key share")).as("작업 행 FOR KEY SHARE").isEqualTo(GRANTED);
            assertThat(probe(dataSource, "ai_reply_jobs", job, "no key update")).as("작업 행 FOR NO KEY UPDATE").isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probe(dataSource, "comments", t.trigger(), "share")).as("트리거 FOR SHARE(다른 FOR SHARE 와 호환)").isEqualTo(GRANTED);
            assertThat(probe(dataSource, "comments", t.trigger(), "no key update")).as("트리거 삭제가 쓰는 FOR NO KEY UPDATE 는 완료와 직렬화").isEqualTo(LOCK_NOT_AVAILABLE);
        }
    }

    @Test
    @DisplayName("T6-4b: AI 댓글 INSERT 만 쥔 상태(작업 행 미갱신)에서 작업 행은 FK 검사의 KEY SHARE 와 NO KEY UPDATE 가 호환되고 FOR UPDATE 는 충돌한다 → claim 은 FOR NO KEY UPDATE")
    void t6_4b_insertOnlyKeyShareOnJobRow() throws Exception {
        Convo t = thread();
        UUID job = job(t.trigger(), "RUNNING");
        try (HeldTransaction hold = hold(() -> insertResultComment(t, job))) {
            assertThat(probe(dataSource, "ai_reply_jobs", job, "key share")).as("FOR KEY SHARE").isEqualTo(GRANTED);
            assertThat(probe(dataSource, "ai_reply_jobs", job, "no key update")).as("FOR NO KEY UPDATE").isEqualTo(GRANTED);
            assertThat(probe(dataSource, "ai_reply_jobs", job, "update")).as("FOR UPDATE").isEqualTo(LOCK_NOT_AVAILABLE);
        }
    }
}
