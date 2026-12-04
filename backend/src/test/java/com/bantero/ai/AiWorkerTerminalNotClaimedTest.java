package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * RT-43 정산표 #26(종료 상태에서 임의 이벤트 → 0행)의 claim 쪽. 종료 상태(SUCCEEDED·SKIPPED·CANCELLED·FAILED) 작업의 가시 시각이 과거여도 운영 claimer
 * ({@code claimer.claim()}·{@code worker.runOnce()})가 그 작업을 선택하지 않는다. 종료 작업은 실제 경로로 만든 뒤(SUCCEEDED·SKIPPED·FAILED 는 워커, CANCELLED 는 호출 전 취소)
 * 시각만 과거로 돌린다. 선택하지 않았다는 것은 상태·attempt·실패 코드·예약 날짜·예산·댓글 수가 그대로이고 결과가 Empty/IDLE 이라는 것으로 확인한다.
 * 같은 큐의 정상 QUEUED 작업은 종료 작업이 앞(더 오래된 시각)에 있어도 정상 claim 된다(pick 이 종료 행을 제외할 뿐 큐 자체는 살아 있다).
 */
class AiWorkerTerminalNotClaimedTest extends AiWorkerTestBase {


    /** JDBC 배열 컬럼(context_comment_ids)은 객체 동일성으로 비교되므로 값을 문자열로 바꿔 비교한다. */
    private Map<String, String> snap(UUID id) {
        Map<String, String> m = new java.util.TreeMap<>();
        job(id).forEach((k, v) -> m.put(k, String.valueOf(v)));
        return m;
    }

    private UUID driveToTerminal(String status) throws Exception {
        Trigger t = trigger();
        switch (status) {
            case "SUCCEEDED" -> worker.runOnce();
            case "SKIPPED" -> {
                client.script = r -> new AiReplyResult.Skip();
                worker.runOnce();
            }
            case "FAILED" -> {
                client.script = r -> new AiReplyResult.Permanent("X");
                worker.runOnce();
            }
            case "CANCELLED" -> {
                deleteComment(t.commentId());
                assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cancelled(t.jobId()));
            }
            default -> throw new IllegalArgumentException(status);
        }
        assertThat(status(t.jobId())).isEqualTo(status);
        client.reset();
        return t.jobId();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"SUCCEEDED", "SKIPPED", "CANCELLED", "FAILED"})
    @DisplayName("RT-43 #26: 종료 상태 작업은 가시 시각이 한참 과거여도 claimer·runOnce 가 선택하지 않고, 상태·attempt·예약·소비·댓글이 그대로다")
    void terminalJobsAreNotClaimed(String terminal) throws Exception {
        UUID id = driveToTerminal(terminal);
        jdbc.sql("update ai_reply_jobs set next_attempt_at = :n where id = :id").param("id", id)
                .param("n", OffsetDateTime.ofInstant(T0.minusSeconds(86_400), ZoneOffset.UTC)).update(); // QUEUED pick 의 조건(시각)을 만족시킨다
        clock.set(T0.plusSeconds(3_600)); // lease(90초)보다 한참 뒤
        Map<String, String> jobBefore = snap(id);
        List<Map<String, Object>> budgetsBefore = jdbc.sql("select * from ai_daily_budgets order by budget_date_utc").query().listOfRows();
        long commentsBefore = count("select count(*) from comments");
        long aiCommentsBefore = aiCommentsOf(id);
        assertThat(aiCommentsBefore).as("SUCCEEDED 만 결과 댓글 1개").isEqualTo("SUCCEEDED".equals(terminal) ? 1 : 0);

        assertThat(claimer.claim()).as("claimer 는 종료 작업을 고르지 않는다").isInstanceOf(ClaimResult.Empty.class);
        assertThat(worker.runOnce()).as("워커도 처리할 일이 없다").isEqualTo(AiReplyWorker.RunResult.IDLE);

        assertThat(snap(id)).as("작업 행 전체(상태·attempt·실패 코드·예약 날짜 포함)").isEqualTo(jobBefore);
        assertThat(status(id)).isEqualTo(terminal);
        assertThat(attempt(id)).isEqualTo(Integer.parseInt(jobBefore.get("attempt_count")));
        assertThat(jdbc.sql("select * from ai_daily_budgets order by budget_date_utc").query().listOfRows()).as("예약·소비").isEqualTo(budgetsBefore);
        assertThat(count("select count(*) from comments")).isEqualTo(commentsBefore);
        assertThat(aiCommentsOf(id)).isEqualTo(aiCommentsBefore);
        assertThat(client.calls).as("모델 호출 없음").isEmpty();

        Trigger normal = trigger(); // 종료 작업이 더 오래된 시각이어도 정상 작업은 claim 된다
        ClaimResult.Claimed c = claimOne();
        assertThat(c.jobId()).isEqualTo(normal.jobId());
        assertThat(snap(id)).as("정상 claim 뒤에도 종료 작업은 그대로").isEqualTo(jobBefore);
    }
}
