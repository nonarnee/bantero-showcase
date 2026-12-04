package com.bantero.ai;

import static com.bantero.support.DbFixtures.HUMAN;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.comment.CommentDeleteService;
import com.bantero.support.HeldTransaction;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 완료(Reply)와 트리거 삭제의 경쟁이 PostgreSQL 에서 올바르게 직렬화되는지(RT-44 의 최소판, CEO 2026-11-01).
 * 서비스 메서드(삭제)와 실제 {@link AiJobCompleter} 를 쓰고, 대기는 {@code pg_stat_activity} 의 쿼리 텍스트로 "의도한 문장이 락에서 기다리는지" 확인한 뒤에 락을 푼다(sleep 으로 순서를 가정하지 않는다).
 * 단일 실행의 인터리빙 관찰이며 교착 부재나 임의의 인터리빙에 대한 증명이 아니다.
 */
class AiWorkerCompletionRaceTest extends AiWorkerTestBase {

    @Autowired CommentDeleteService deleteService;

    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    private static final AiReplyResult.Reply REPLY = new AiReplyResult.Reply("경쟁 시험 답글이에요.", "stub-test", "stub-v1");

    private Future<CompletionOutcome> completeAsync(ClaimResult.Claimed c) {
        return pool.submit(() -> completer.completeReply(c, REPLY.text(), REPLY, List.of(), completer.newDeadline()));
    }

    @Test
    @DisplayName("삭제가 먼저: 삭제가 트리거 행 락을 쥐고 있으면 완료의 FOR SHARE 가 기다리고, 삭제 커밋 뒤 CANCELLED 로 닫히며 AI 댓글은 생기지 않는다")
    void deleteFirstThenCompletionCancels() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed c = claimOne();
        Future<CompletionOutcome> completion;
        try (HeldTransaction delete = new HeldTransaction(transactionManager, pool, () -> deleteService.delete(HUMAN, t.commentId()))) {
            completion = completeAsync(c);
            HeldTransaction.awaitBlocked(jdbc, "for share"); // 완료가 트리거 FOR SHARE 에서 기다린다
            assertThat(completion.isDone()).as("삭제가 커밋되기 전에는 완료가 끝나지 않는다").isFalse();
            assertThat(aiCommentsOf(t.jobId())).isZero();
        }
        assertThat(completion.get(15, TimeUnit.SECONDS)).isEqualTo(CompletionOutcome.APPLIED_CANCELLED);
        assertThat(status(t.jobId())).isEqualTo("CANCELLED");
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertThat(count("select count(*) from comments where id = '" + t.commentId() + "' and status = 'DELETED'")).isEqualTo(1);
    }

    @Test
    @DisplayName("완료가 먼저: 완료가 트리거 FOR SHARE 를 쥔 채 진행 중이면 삭제가 기다리고, 완료가 커밋된 뒤에 삭제된다 — AI 댓글과 SUCCEEDED 는 유지된다")
    void completionFirstThenDeleteWaits() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed c = claimOne();
        Future<CompletionOutcome> completion;
        Future<?> deletion;
        // 작업 행 락을 쥐어 완료를 "트리거 FOR SHARE 를 잡은 뒤 작업 UPDATE 에서 기다리는" 지점에 세운다.
        try (HeldTransaction jobLock = new HeldTransaction(transactionManager, pool,
                () -> jdbc.sql("select id from ai_reply_jobs where id = :id for no key update").param("id", t.jobId()).query(UUID.class).single())) {
            completion = completeAsync(c);
            HeldTransaction.awaitBlocked(jdbc, "context_comment_ids = cast"); // 완료의 작업 UPDATE 가 대기 = 이미 트리거 FOR SHARE 를 쥐었다
            deletion = pool.submit(() -> deleteService.delete(HUMAN, t.commentId()));
            HeldTransaction.awaitBlocked(jdbc, "deleted_at"); // 삭제 UPDATE 가 완료의 FOR SHARE 에 막혀 기다린다
            assertThat(deletion.isDone()).isFalse();
            assertThat(count("select count(*) from comments where id = '" + t.commentId() + "' and status = 'ACTIVE'")).as("삭제는 아직 적용되지 않았다").isEqualTo(1);
        }
        assertThat(completion.get(15, TimeUnit.SECONDS)).isEqualTo(CompletionOutcome.APPLIED);
        deletion.get(15, TimeUnit.SECONDS);
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
        assertThat(count("select count(*) from comments where id = '" + t.commentId() + "' and status = 'DELETED'")).isEqualTo(1);
    }
}
