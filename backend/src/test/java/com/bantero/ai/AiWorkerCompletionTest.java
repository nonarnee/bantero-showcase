package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DbFixtures;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 완료 트랜잭션과 N3(0행 판정)·fencing(정산표 #15~#26, RT-43·45~47·56·57·65). claim/complete 빈을 직접 호출해 재점유·복구를 재현한다.
 * 로컬 단일 실행이며 완료↔삭제의 동시 직렬화(RT-44)와 락 모드(RT-49)는 PR ④ 범위다.
 */
class AiWorkerCompletionTest extends AiWorkerTestBase {

    private static final AiReplyResult.Reply REPLY = new AiReplyResult.Reply("완료 시험 답글이에요.", "stub-test", "stub-v1");

    private CompletionOutcome reply(ClaimResult.Claimed c) {
        return completer.completeReply(c, REPLY.text(), REPLY, List.of(), completer.newDeadline());
    }

    @Test
    @DisplayName("#16: runOnce 전체 경로 — SUCCEEDED, AI 댓글 1개(작성자·부모·model_id·prompt_version·context), 소비 1칸, lease NULL")
    void successPath() throws Exception {
        Trigger t = trigger();
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        var row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("SUCCEEDED");
        assertThat(row.get("lease_until")).isNull();
        assertThat(row.get("model_id")).isEqualTo("stub-test");
        assertThat(row.get("prompt_version")).isEqualTo("stub-v1");
        assertThat((java.sql.Array) row.get("context_comment_ids")).isNotNull();
        var ai = jdbc.sql("select author_id, reply_to_comment_id, root_comment_id, status, body, created_at from comments where generated_by_job_id = :j")
                .param("j", t.jobId()).query().singleRow();
        assertThat(ai.get("author_id")).isEqualTo(DbFixtures.AI);
        assertThat(ai.get("reply_to_comment_id")).isEqualTo(t.commentId());
        assertThat(ai.get("root_comment_id")).isEqualTo(nasaRoot);
        assertThat(ai.get("status")).isEqualTo("ACTIVE");
        assertThat(ai.get("body")).isEqualTo("가짜 답글이에요.");
        assertThat(budget(day(T0))).containsExactly(0, 1);
        assertThat(client.calls).hasSize(1);
        assertThat(client.calls.get(0).attempt()).isEqualTo(1);
        assertThat(worker.availablePermits()).isEqualTo(2);
    }

    @Test
    @DisplayName("AI 댓글 시각은 트리거 댓글보다 뒤다(GREATEST): 트리거가 미래 시각이어도 순서가 뒤집히지 않는다")
    void aiCommentIsAfterTrigger() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update comments set created_at = created_at + interval '1 hour' where id = :id").param("id", t.commentId()).update();
        claimOne();
        assertThat(reply(new ClaimResult.Claimed(t.jobId(), 1, t.commentId(), DbFixtures.AI, null))).isEqualTo(CompletionOutcome.APPLIED);
        assertThat(count("select count(*) from comments ai join comments p on p.id = ai.reply_to_comment_id where ai.generated_by_job_id = '" + t.jobId() + "' and ai.created_at > p.created_at")).isEqualTo(1);
    }

    @Test
    @DisplayName("#17: 호출 중 트리거가 삭제되면 CANCELLED 이고 결과는 폐기된다(AI 댓글 0, 소비는 유지)")
    void triggerDeletedDuringCall() throws Exception {
        Trigger t = trigger();
        client.script = r -> {
            deleteComment(t.commentId());
            return REPLY;
        };
        worker.runOnce();
        assertThat(status(t.jobId())).isEqualTo("CANCELLED");
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertThat(budget(day(T0))).containsExactly(0, 1);
    }

    @Test
    @DisplayName("#18·#21: Skip → SKIPPED, Permanent → FAILED(PERMANENT_ERROR)")
    void skipAndPermanent() throws Exception {
        Trigger a = trigger();
        client.script = r -> new AiReplyResult.Skip();
        worker.runOnce();
        assertThat(status(a.jobId())).isEqualTo("SKIPPED");
        assertThat(job(a.jobId()).get("failure_code")).isNull();

        Trigger b = trigger();
        client.script = r -> new AiReplyResult.Permanent("X");
        worker.runOnce();
        assertThat(job(b.jobId()).get("failure_code")).isEqualTo("PERMANENT_ERROR");
        assertThat(aiCommentsOf(a.jobId()) + aiCommentsOf(b.jobId())).isZero();
        assertThat(budget(day(T0))).as("호출마다 슬롯 소비").containsExactly(0, 2);
    }

    @Test
    @DisplayName("#22: 출력 검증 실패(빈 문자열, 501자, 불가시 문자, 보이는 글자 없음) → FAILED(INVALID_OUTPUT), 댓글 없음")
    void invalidOutput() throws Exception {
        for (String bad : new String[] {"", "   ", "가".repeat(501), "안녕​하세요", "‍"}) {
            Trigger t = trigger();
            client.script = r -> new AiReplyResult.Reply(bad, "stub-test", "stub-v1");
            worker.runOnce();
            assertThat(job(t.jobId()).get("failure_code")).as("본문 길이 %d", bad.length()).isEqualTo("INVALID_OUTPUT");
            assertThat(aiCommentsOf(t.jobId())).isZero();
        }
        Trigger ok = trigger();
        client.script = r -> new AiReplyResult.Reply("가".repeat(500), "stub-test", "stub-v1");
        worker.runOnce();
        assertThat(status(ok.jobId())).as("500자는 허용").isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("#23: 알 수 없는 예외 → FAILED(UNEXPECTED), 재시도하지 않는다")
    void unexpectedException() throws Exception {
        Trigger t = trigger();
        client.script = r -> {
            throw new IllegalStateException("공급자 원문 오류 — 이 문장은 DB 에 저장되지 않는다");
        };
        worker.runOnce();
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("UNEXPECTED");
        assertThat(attempt(t.jobId())).isEqualTo(1);
        assertThat(job(t.jobId()).values().toString()).doesNotContain("공급자 원문");
        assertThat(worker.availablePermits()).isEqualTo(2);
    }

    @Test
    @DisplayName("#19·#8·RT-65: 시도별 동작 — 1회차 Transient → QUEUED(backoff 30초, 예약 없음) → 때가 되면 2회차 Reply 로 SUCCEEDED, 소비 2칸")
    void transientThenReply() throws Exception {
        Trigger t = trigger();
        client.script = r -> r.attempt() == 1 ? new AiReplyResult.Transient("T") : ScriptedClient.defaultReply(r);
        worker.runOnce();
        var row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("QUEUED");
        assertThat(row.get("attempt_count")).isEqualTo(1);
        assertThat(row.get("reserved_budget_date")).isNull();
        assertThat(instant(row.get("next_attempt_at"))).isEqualTo(T0.plusSeconds(30));
        assertThat(worker.runOnce()).as("backoff 중").isEqualTo(AiReplyWorker.RunResult.IDLE);
        clock.set(T0.plusSeconds(30));
        worker.runOnce();
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
        assertThat(attempt(t.jobId())).isEqualTo(2);
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
        assertThat(budget(day(T0))).containsExactly(0, 2);
    }

    @Test
    @DisplayName("#20·RT-65: Transient 가 한도에 도달하면 FAILED(TRANSIENT_ERROR) — 전 과정에서 QUEUED 이면서 attempt ≥ MAX 인 행이 없다")
    void transientExhausted() throws Exception {
        Trigger t = trigger();
        client.script = r -> new AiReplyResult.Transient("T");
        worker.runOnce();
        assertThat(count("select count(*) from ai_reply_jobs where status = 'QUEUED' and attempt_count >= 2")).isZero();
        clock.set(T0.plusSeconds(30));
        worker.runOnce();
        var row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("failure_code")).isEqualTo("TRANSIENT_ERROR");
        assertThat(row.get("attempt_count")).isEqualTo(2);
        assertThat(count("select count(*) from ai_reply_jobs where status = 'QUEUED' and attempt_count >= 2")).isZero();
        assertThat(budget(day(T0))).containsExactly(0, 2);
    }

    @Test
    @DisplayName("RT-47: 같은 결과를 두 번 저장해도 AI 댓글은 1개 — 두 번째는 ALREADY_APPLIED(멱등 성공)")
    void duplicateCompletionIsIdempotent() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed c = claimOne();
        assertThat(reply(c)).isEqualTo(CompletionOutcome.APPLIED);
        assertThat(reply(c)).isEqualTo(CompletionOutcome.ALREADY_APPLIED);
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("RT-45·56 (N2): 재점유된 뒤 도착한 낡은 완료는 아무것도 쓰지 않는다 — SUPERSEDED, 댓글 0, 재점유 상태 유지")
    void staleCompletionAfterReclaim() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed stale = claimOne();
        clock.set(T0.plusSeconds(91));
        ClaimResult.Claimed fresh = claimOne();
        assertThat(fresh.attempt()).isEqualTo(2);
        assertThat(reply(stale)).isEqualTo(CompletionOutcome.SUPERSEDED);
        assertThat(aiCommentsOf(t.jobId())).isZero();
        var row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("RUNNING");
        assertThat(row.get("attempt_count")).isEqualTo(2);
        assertThat(row.get("model_id")).isNull();
        assertThat(reply(fresh)).isEqualTo(CompletionOutcome.APPLIED);
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
    }

    @Test
    @DisplayName("RT-56: 재점유된 뒤의 낡은 Skip·Transient·Permanent·UNEXPECTED 마킹은 0행이고 재점유 상태를 덮어쓰지 않는다")
    void staleNonReplyEventsAreFenced() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed stale = claimOne();
        clock.set(T0.plusSeconds(91));
        claimOne();
        var before = job(t.jobId());
        long d = completer.newDeadline();
        assertThat(completer.finish(stale, "SKIPPED", null, d)).isEqualTo(CompletionOutcome.FENCED_NOOP);
        assertThat(completer.finish(stale, "FAILED", "PERMANENT_ERROR", d)).isEqualTo(CompletionOutcome.FENCED_NOOP);
        assertThat(completer.finish(stale, "FAILED", "UNEXPECTED", d)).isEqualTo(CompletionOutcome.FENCED_NOOP);
        assertThat(completer.transientFailure(stale, d)).isEqualTo(CompletionOutcome.FENCED_NOOP);
        var after = job(t.jobId());
        assertThat(after.get("status")).isEqualTo("RUNNING");
        assertThat(after.get("attempt_count")).isEqualTo(2);
        assertThat(after.get("lease_until")).isEqualTo(before.get("lease_until"));
        assertThat(after.get("updated_at")).isEqualTo(before.get("updated_at"));
    }

    @Test
    @DisplayName("RT-57 (N3): 복구가 FAILED(LEASE_EXPIRED)로 먼저 닫았다면(attempt 는 그대로) 같은 attempt 의 완료도 성공으로 오인하지 않는다 — LOST_TO_RECOVERY, 댓글 0")
    void completionAfterRecoveryClosedIsNotSuccess() throws Exception {
        Trigger t = trigger();
        claimOne();
        clock.set(T0.plusSeconds(91));
        ClaimResult.Claimed second = claimOne(); // attempt 2 = MAX
        clock.set(T0.plusSeconds(200));
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cleaned(t.jobId())); // FAILED(LEASE_EXPIRED), attempt_count 는 2 그대로
        assertThat(reply(second)).isEqualTo(CompletionOutcome.LOST_TO_RECOVERY);
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("LEASE_EXPIRED");
    }

    @Test
    @DisplayName("N3: 이미 CANCELLED 로 닫힌 작업의 완료는 CLOSED_CANCELLED, 다른 최종 상태는 CLOSED_OTHER 이며 어느 쪽도 쓰지 않는다")
    void completionOnClosedJobs() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed c = claimOne();
        deleteComment(t.commentId());
        assertThat(reply(c)).isEqualTo(CompletionOutcome.APPLIED_CANCELLED);
        assertThat(reply(c)).isEqualTo(CompletionOutcome.CLOSED_CANCELLED);

        Trigger u = trigger();
        ClaimResult.Claimed d = claimOne();
        assertThat(completer.finish(d, "FAILED", "PERMANENT_ERROR", completer.newDeadline())).isEqualTo(CompletionOutcome.APPLIED_TERMINAL);
        assertThat(reply(d)).isEqualTo(CompletionOutcome.CLOSED_OTHER);
        assertThat(aiCommentsOf(u.jobId())).isZero();
    }

    @Test
    @DisplayName("N3: SUCCEEDED 인데 결과 댓글이 없는 데이터(불변식 위반)는 성공으로 오인하지 않고 ANOMALY 로 보고한다")
    void succeededWithoutCommentIsAnomaly() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed c = claimOne();
        jdbc.sql("update ai_reply_jobs set status = 'SUCCEEDED', lease_until = null where id = :id").param("id", t.jobId()).update();
        assertThat(reply(c)).isEqualTo(CompletionOutcome.ANOMALY);
    }

    @Test
    @DisplayName("RT-47: AI 댓글 INSERT 가 실패하면 작업 UPDATE 도 함께 롤백된다 — RUNNING 유지, 재시도하지 않고 포기(ABANDONED), 예산 변화 없음")
    void insertFailureRollsBackJobUpdate() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed c = claimOne();
        // 같은 작업 id 의 결과 댓글을 미리 넣어 unique(generated_by_job_id) 위반을 만든다(코드 결함이 fencing 을 우회하는 상황의 모사).
        db.comment(UUID.randomUUID(), DbFixtures.POST_1, DbFixtures.AI, nasaRoot, t.commentId(), "미리 넣은 결과", "ACTIVE", OffsetDateTime.now().plusHours(1), null, null);
        jdbc.sql("update comments set generated_by_job_id = :j where body = '미리 넣은 결과'").param("j", t.jobId()).update();
        int[] budgetBefore = budget(day(T0));
        assertThat(reply(c)).isEqualTo(CompletionOutcome.ABANDONED);
        var row = job(t.jobId());
        assertThat(row.get("status")).as("작업 UPDATE 도 롤백").isEqualTo("RUNNING");
        assertThat(row.get("model_id")).isNull();
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
        assertThat(budget(day(T0))).containsExactly(budgetBefore[0], budgetBefore[1]);
    }

    @Test
    @DisplayName("컨텍스트: 같은 스레드의 ACTIVE 댓글만 최대 10개, 오래된 것부터, 삭제된 댓글은 제외하고 쓴 id 를 context_comment_ids 에 보존한다")
    void contextExcludesDeletedAndIsCapped() throws Exception {
        UUID parent = nasaRoot;
        UUID deleted = null;
        for (int i = 0; i < 12; i++) {
            parent = comment(i % 2 == 0 ? DbFixtures.HUMAN : DbFixtures.AI, nasaRoot, parent, "맥락 " + i);
            if (i == 5) {
                deleted = parent;
            }
        }
        deleteComment(deleted);
        Trigger t = trigger();
        worker.runOnce();
        var ctx = client.calls.get(0).context();
        assertThat(ctx).hasSize(10);
        assertThat(ctx).extracting(AiReplyRequest.ContextComment::id).doesNotContain(deleted);
        assertThat(ctx.get(ctx.size() - 1).id()).as("마지막이 트리거").isEqualTo(t.commentId());
        assertThat(ctx.stream().map(AiReplyRequest.ContextComment::body)).doesNotContainNull();
        assertThat(ctx.get(0).id()).as("부모(나사 원댓글)는 최근 창 밖이어도 항상 포함되고 시간순으로 맨 앞이다").isEqualTo(nasaRoot);
        assertThat(client.calls.get(0).parentCommentId()).isEqualTo(nasaRoot);
        assertThat(ctx).extracting(AiReplyRequest.ContextComment::id).doesNotHaveDuplicates();
        // 실제 동작 변경에 따른 기대값 수정: 저장 id 는 조회한 전체가 아니라 요청에 실린 댓글 id 와 정확히(순서까지) 같다
        String stored = jdbc.sql("select context_comment_ids::text from ai_reply_jobs where id = :id").param("id", t.jobId()).query(String.class).single();
        assertThat(stored).isEqualTo(ctx.stream().map(c -> c.id().toString()).collect(java.util.stream.Collectors.joining(",", "{", "}")));
        assertThat(ctx.toString()).as("toString 에 본문 없음").doesNotContain("맥락");
        assertThat(client.calls.get(0).toString()).doesNotContain("맥락");
    }
}
