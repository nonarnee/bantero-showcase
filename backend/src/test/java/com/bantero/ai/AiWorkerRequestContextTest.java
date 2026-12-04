package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import com.bantero.ai.AiWorkerRepository.TargetRow;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 호출 전 종료 분기와 요청 문맥(계약 §3.1.4 #30·#31, §4.2). 모두 실제 PostgreSQL 이고 외부 호출은 시험용 클라이언트뿐이다.
 * 호출 전 종료는 소비된 슬롯을 유지하며(예산 UPDATE 없음) 허가증은 {@code runOnce} 가 반납한다.
 */
@ExtendWith(OutputCaptureExtension.class)
class AiWorkerRequestContextTest extends AiConcurrencyTestBase {

    @MockitoSpyBean AiWorkerRepository repo;

    /** 작업 행 전체와 예산 행을 문자열로 만든다(JDBC 배열 컬럼은 객체 동일성으로 비교되므로). */
    private Map<String, String> snap(UUID jobId) {
        return job(jobId).entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> String.valueOf(e.getValue())));
    }

    /** 워커의 읽기 전용 트랜잭션 안에서 불리므로 같은 스레드의 JdbcClient 는 그 트랜잭션에 합류한다. 삭제는 다른 스레드(별도 트랜잭션)로 커밋한다. */
    private void deleteFromOtherTransaction(UUID commentId) {
        java.util.concurrent.CompletableFuture.runAsync(() -> deleteComment(commentId)).join();
    }

    private void assertClosedWithoutCall(UUID jobId, String status, String failureCode) {
        assertThat(client.calls).as("외부 호출 0").isEmpty();
        assertThat(worker.availablePermits()).as("허가증 반납").isEqualTo(2);
        assertThat(status(jobId)).isEqualTo(status);
        assertThat(job(jobId).get("failure_code")).isEqualTo(failureCode);
        assertThat(attempt(jobId)).as("claim 에서 올라간 attempt 유지").isEqualTo(1);
        assertThat(job(jobId).get("reserved_budget_date")).isNull();
        assertThat(job(jobId).get("lease_until")).isNull();
        assertThat(budget(day(T0))).as("claim 에서 소비된 슬롯 유지, 환불·추가 소비 없음").containsExactly(0, 1);
        assertThat(aiCommentsOf(jobId)).isZero();
        assertAudit("호출 전 종료");
    }

    @Test
    @DisplayName("#30: claim 뒤 호출 전에 트리거가 DELETED 이면 호출 없이 CANCELLED — 소비 유지, 허가증 반납, 감사 I1~I7 유지")
    void triggerDeletedBeforeCall(CapturedOutput output) throws Exception {
        Trigger t = trigger();
        int logStart = output.getAll().length(); // MockMvc 가 요청 본문을 출력하므로 워커 실행 이후의 출력만 본다
        doAnswer(inv -> {
            deleteFromOtherTransaction(t.commentId()); // claim(트리거 ACTIVE 확인) 이후 컨텍스트 읽기 전에 삭제된다
            return inv.callRealMethod();
        }).when(repo).readTarget(any());

        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertClosedWithoutCall(t.jobId(), "CANCELLED", null);
        assertThat(output.getAll().substring(logStart)).as("로그에 본문 없음").doesNotContain("질문이에요");
    }

    @Test
    @DisplayName("#30 완료 실패: 호출 전 종료 UPDATE 가 실패하면 RUNNING 이 남고 lease 복구가 슬롯을 더 소비하지 않고 CANCELLED 로 닫는다")
    void closeFailureLeavesRunningThenRecovers() throws Exception {
        Trigger t = trigger();
        doAnswer(inv -> {
            deleteFromOtherTransaction(t.commentId());
            return inv.callRealMethod();
        }).when(repo).readTarget(any());
        doThrow(new DataAccessResourceFailureException("연결 실패")).when(repo).finishRunning(any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any());

        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(attempt(t.jobId())).isEqualTo(1);
        assertThat(client.calls).isEmpty();
        assertThat(worker.availablePermits()).isEqualTo(2);
        assertThat(budget(day(T0))).containsExactly(0, 1);

        doCallRealMethod().when(repo).finishRunning(any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any());
        clock.set(T0.plusSeconds(91));
        worker.runOnce();
        assertClosedWithoutCall(t.jobId(), "CANCELLED", null); // 복구(#14)는 DELETED 를 보고 소비 없이 닫는다
    }

    @Test
    @DisplayName("#30 0행(fencing): 읽기와 종료 UPDATE 사이에 다른 경로가 먼저 작업을 닫았으면 덮어쓰지 않고 \"호출 전 종료\" 로 기록하지도 않는다")
    void fencedNoopIsNotReportedAsClosed(CapturedOutput output) throws Exception {
        Trigger t = trigger();
        int logStart = output.getAll().length();
        doAnswer(inv -> {
            deleteFromOtherTransaction(t.commentId());
            java.util.concurrent.CompletableFuture.runAsync(() -> jdbc.sql(
                    "update ai_reply_jobs set status = 'CANCELLED', lease_until = null where id = :id").param("id", t.jobId()).update()).join(); // 복구가 먼저 닫은 상황
            return inv.callRealMethod();
        }).when(repo).readTarget(any());

        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertClosedWithoutCall(t.jobId(), "CANCELLED", null);
        String log = output.getAll().substring(logStart);
        assertThat(log).contains("완료 UPDATE 0행(fencing)").contains("호출 전 종료 미적용").doesNotContain("호출 전 종료: ");
    }

    @Test
    @DisplayName("#31: 트리거 ACTIVE 이고 부모가 삭제됐으면 호출 없이 FAILED(UNEXPECTED), 소비 유지")
    void parentDeleted(CapturedOutput output) throws Exception {
        Trigger t = trigger();
        int logStart = output.getAll().length();
        deleteComment(nasaRoot); // 정상 제품 경로는 아니다(현재 API 로 AI 댓글은 삭제할 수 없다): 입력 유효성 분기의 시험용 주입
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertClosedWithoutCall(t.jobId(), "FAILED", "UNEXPECTED");
        assertThat(output.getAll().substring(logStart)).doesNotContain("질문이에요");
    }

    /** 실제 읽기 결과를 바탕으로 한 부분만 비운 결과를 주입하고 한 번 돌린 뒤 호출 전 FAILED(UNEXPECTED) 종료를 확인한다. */
    private void injectAndExpectUnexpected(java.util.function.Function<TargetRow, Optional<TargetRow>> inject) throws Exception {
        Trigger t = trigger();
        TargetRow real = repo.readTarget(t.commentId()).orElseThrow();
        doReturn(inject.apply(real)).when(repo).readTarget(any());
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertClosedWithoutCall(t.jobId(), "FAILED", "UNEXPECTED");
    }

    @Test
    @DisplayName("#31: 부모 행이 없으면(읽기 결과 주입) 호출 없이 FAILED(UNEXPECTED), 소비 유지")
    void parentRowMissing() throws Exception {
        injectAndExpectUnexpected(r -> Optional.of(new TargetRow(r.triggerStatus(), r.triggerAuthorKind(), r.triggerBody(), r.parentId(), null, null, null, r.postTitle(), r.postBody())));
    }

    @Test
    @DisplayName("#31: 게시글 행이 없으면(읽기 결과 주입) 호출 없이 FAILED(UNEXPECTED), 소비 유지")
    void postRowMissing() throws Exception {
        injectAndExpectUnexpected(r -> Optional.of(new TargetRow(r.triggerStatus(), r.triggerAuthorKind(), r.triggerBody(), r.parentId(), r.parentStatus(), r.parentAuthorKind(), r.parentBody(), null, null)));
    }

    @Test
    @DisplayName("#31: 트리거 행 자체가 없으면(읽기 결과 주입) 호출 없이 FAILED(UNEXPECTED), 소비 유지")
    void triggerRowMissing() throws Exception {
        injectAndExpectUnexpected(r -> Optional.empty());
    }

    @Test
    @DisplayName("대상 읽기 예외는 불변식 위반과 구분된다: RUNNING 유지, 호출 없음, 허가증 반납, lease 복구가 슬롯을 한 칸 더 소비해 완료")
    void readExceptionKeepsRecoveryPath() throws Exception {
        Trigger t = trigger();
        doThrow(new DataAccessResourceFailureException("연결 실패")).when(repo).readTarget(any());
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertThat(client.calls).isEmpty();
        assertThat(worker.availablePermits()).isEqualTo(2);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(budget(day(T0))).containsExactly(0, 1);

        doCallRealMethod().when(repo).readTarget(any());
        clock.set(T0.plusSeconds(91));
        worker.runOnce();
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
        assertThat(attempt(t.jobId())).isEqualTo(2);
        assertThat(budget(day(T0))).containsExactly(0, 2);
    }

    @Test
    @DisplayName("정상 경로: 요청에 게시글·부모·트리거가 실리고 context_comment_ids 는 요청에 실린 id 와 같다 — 사용자 본문은 로그에 없다")
    void normalRequestCarriesPostParentTriggerAndStoresIncludedIds(CapturedOutput output) throws Exception {
        Trigger t = trigger();
        int logStart = output.getAll().length();
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        AiReplyRequest request = client.calls.get(0);

        assertThat(request.post().title()).isNotBlank();
        assertThat(request.post().body()).isNotBlank();
        assertThat(request.parentCommentId()).isEqualTo(nasaRoot);
        assertThat(request.context()).extracting(AiReplyRequest.ContextComment::id).contains(nasaRoot, t.commentId());
        assertThat(request.context().get(request.context().size() - 1).id()).isEqualTo(t.commentId());

        String stored = jdbc.sql("select context_comment_ids::text from ai_reply_jobs where id = :id").param("id", t.jobId()).query(String.class).single();
        assertThat(stored).isEqualTo(request.includedCommentIds().stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}")));
        assertThat(output.getAll().substring(logStart)).doesNotContain("질문이에요").doesNotContain("가짜 답글이에요");
        assertAudit("정상 경로");
    }
}
