package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.bantero.ai.AiReplyWorker.RunResult;
import com.bantero.ai.WorkerCircuitBreaker.State;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * F4 2단계 서비스 수준 시험(실제 PostgreSQL + 저장소 스파이): RT-87(backoff)·88(롤백 독립)·91(재선택 방지)·92(RUNNING 만료 poison)·96(COMMIT 유실)·98(CHECK)·99(리셋).
 * 3회 이후 5분 반복은 3단계(FAILED(CLAIM_FAILED)·예약 해제) 이전의 임시 정책이며 이 시험은 종결을 기대하지 않는다.
 */
class AiWorkerClaimFailureRecordTest extends AiWorkerTestBase {

    @MockitoSpyBean AiWorkerRepository repo;
    @org.springframework.beans.factory.annotation.Autowired ClaimFailureRecorder recorder;

    private final Logger classLogger = (Logger) LoggerFactory.getLogger(ClaimFailureLogger.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        appender.start();
        classLogger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        classLogger.detachAppender(appender);
    }

    private void poison(UUID triggerCommentId) {
        doThrow(new DataIntegrityViolationException("x", new SQLException("r", "22001"))).when(repo).triggerStatus(eq(triggerCommentId));
    }

    private int count(UUID jobId) {
        return ((Number) job(jobId).get("claim_failure_count")).intValue();
    }

    private Instant nextAttempt(UUID jobId) {
        return instant(job(jobId).get("next_attempt_at"));
    }

    private Instant lease(UUID jobId) {
        return instant(job(jobId).get("lease_until"));
    }

    // ---- RT-87 / RT-88 ----

    @Test
    @DisplayName("RT-87: 첫 실패는 +1분, 이후 +5분, 3회 이후에도 FAILED 가 되지 않고 5분을 반복한다. 상태·시도·예약 날짜는 그대로")
    void backoffSequenceNeverTerminates() throws Exception {
        Trigger t = trigger();
        poison(t.commentId());
        long[] expected = {60, 300, 300, 300, 300};
        for (int i = 0; i < expected.length; i++) {
            assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
            assertThat(count(t.jobId())).isEqualTo(i + 1);
            assertThat(nextAttempt(t.jobId())).isEqualTo(clock.instant().plusSeconds(expected[i]));
            assertThat(status(t.jobId())).isEqualTo("QUEUED");
            assertThat(attempt(t.jobId())).isZero();
            assertThat(job(t.jobId()).get("reserved_budget_date")).as("종결·예약 해제는 3단계").isNotNull();
            assertThat(job(t.jobId()).get("failure_code")).isNull();
            clock.set(clock.instant().plusSeconds(expected[i] + 1));
        }
    }

    @Test
    @DisplayName("RT-88: 롤백 독립성 — claim 트랜잭션은 롤백돼 예산·상태가 그대로이고, 기록만 새 트랜잭션으로 커밋된다")
    void recordSurvivesClaimRollback() throws Exception {
        Trigger t = trigger();
        poison(t.commentId());
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(budget(day(T0))).as("claim 롤백: 예약 그대로").containsExactly(1, 0);
        assertThat(count(t.jobId())).as("기록은 커밋됨").isEqualTo(1);
        assertThat(client.calls).isEmpty();
    }

    // ---- RT-91 ----

    @Test
    @DisplayName("RT-91: backoff 중에는 pick 이 건너뛰고 건강한 작업이 먼저 처리된다. 풀리면 다시 후보가 된다 (앞줄 막힘 해소)")
    void healthyJobPassesPoisonInFront() throws Exception {
        Trigger poisonJob = trigger();
        Trigger healthy = trigger();
        jdbc.sql("update ai_reply_jobs set next_attempt_at = :t where id = :id").param("t", java.sql.Timestamp.from(T0.minusSeconds(10)))
                .param("id", poisonJob.jobId()).update(); // poison 이 가장 오래된 후보(앞줄)
        poison(poisonJob.commentId());

        assertThat(worker.runOnce()).as("poison 이 먼저 선택돼 실패·기록").isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(worker.runOnce()).as("같은 시각 다음 폴링: poison 은 backoff, 건강한 작업이 처리됨").isEqualTo(RunResult.PROCESSED);
        assertThat(status(healthy.jobId())).isEqualTo("SUCCEEDED");
        assertThat(worker.runOnce()).isEqualTo(RunResult.IDLE);

        clock.set(T0.plusSeconds(61));
        assertThat(worker.runOnce()).as("backoff 가 풀리면 다시 후보").isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(count(poisonJob.jobId())).isEqualTo(2);
        assertThat(nextAttempt(poisonJob.jobId())).isEqualTo(T0.plusSeconds(61 + 300));
    }

    // ---- RT-92 ----

    @Test
    @DisplayName("RT-92: lease 만료 RUNNING poison 은 lease_until 이 연장된다(attempt·예산·상태 불변). 연장 안에서는 pickExpiredRunning 이 건너뛴다")
    void expiredRunningPoisonExtendsLease() throws Exception {
        Trigger t = trigger();
        claimOne(); // RUNNING attempt 1, 예산 소비
        assertThat(budget(day(T0))).containsExactly(0, 1);
        poison(t.commentId());
        clock.set(T0.plusSeconds(91)); // lease(90초) 만료

        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(attempt(t.jobId())).isEqualTo(1);
        assertThat(count(t.jobId())).isEqualTo(1);
        assertThat(lease(t.jobId())).isEqualTo(T0.plusSeconds(91 + 60));
        assertThat(budget(day(T0))).as("예산 불변").containsExactly(0, 1);
        assertThat(worker.runOnce()).as("연장 안에서는 선택되지 않음").isEqualTo(RunResult.IDLE);

        clock.set(T0.plusSeconds(91 + 61));
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(lease(t.jobId())).isEqualTo(T0.plusSeconds(91 + 61 + 300));
        assertThat(count(t.jobId())).isEqualTo(2);
    }

    // ---- RT-96 / RT-98 / RT-99 ----

    @Test
    @DisplayName("RT-96: COMMIT 응답 유실 모사 — claim 이 실제로 커밋돼 RUNNING 이 된 작업에 낡은 seen(QUEUED, attempt 0)으로 기록하면 SUPERSEDED, 작업 행·모델 호출 불변")
    void staleSeenAfterCommittedClaim() throws Exception {
        Trigger t = trigger();
        claimOne();
        Instant leaseBefore = lease(t.jobId());
        ClaimFailureRecorder.Result r = recorder.record(t.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0)));
        assertThat(r.outcome()).isEqualTo(ClaimFailureRecorder.Outcome.SUPERSEDED);
        assertThat(count(t.jobId())).isZero();
        assertThat(lease(t.jobId())).isEqualTo(leaseBefore);
        assertThat(client.calls).isEmpty();
    }

    @Test
    @DisplayName("RT-98: R2 의 모든 분기(QUEUED attempt 0, QUEUED attempt ≥ 1, RUNNING)가 실제 V2 CHECK 를 통과한다")
    void allBranchesPassChecks() throws Exception {
        Trigger first = trigger();
        assertThat(recorder.record(first.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0))).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.RECORDED);

        Trigger retry = trigger(); // QUEUED attempt 1 (예약 날짜 NULL)
        jdbc.sql("update ai_reply_jobs set attempt_count = 1, reserved_budget_date = null where id = :id").param("id", retry.jobId()).update();
        assertThat(recorder.record(retry.jobId(), new ClaimSeen("QUEUED", 1, 0, null)).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.RECORDED);
        assertThat(job(retry.jobId()).get("reserved_budget_date")).isNull();

        Trigger running = trigger();
        ClaimResult.Claimed claimed = (ClaimResult.Claimed) claimer.claim();
        assertThat(claimed).isNotNull();
        UUID runningJob = claimed.jobId();
        assertThat(recorder.record(runningJob, new ClaimSeen("RUNNING", 1, 0, null)).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.RECORDED);
        assertThat(status(runningJob)).isEqualTo("RUNNING");
        assertThat(lease(runningJob)).isNotNull();
        assertThat(running).isNotNull();
    }

    @Test
    @DisplayName("RT-99: claim 성공이 claim_failure_count 를 0 으로 되돌린다 (backoff 가 풀린 뒤 정상 처리되면 리셋)")
    void successfulClaimResetsCount() throws Exception {
        Trigger t = trigger();
        poison(t.commentId());
        worker.runOnce();
        clock.set(T0.plusSeconds(61));
        worker.runOnce();
        assertThat(count(t.jobId())).isEqualTo(2);

        org.mockito.Mockito.doCallRealMethod().when(repo).triggerStatus(any());
        clock.set(T0.plusSeconds(61 + 301));
        assertThat(worker.runOnce()).isEqualTo(RunResult.PROCESSED);
        assertThat(count(t.jobId())).isZero();
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("이미 더 먼 시각으로 미뤄진 작업은 기록이 대기를 단축하지 않는다(greatest) — 3단계의 더 긴 보류 같은 값을 보호한다")
    void recordNeverShortensLongerWait() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set next_attempt_at = :t where id = :id").param("t", java.sql.Timestamp.from(T0.plusSeconds(3600)))
                .param("id", t.jobId()).update();
        assertThat(recorder.record(t.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0))).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.RECORDED);
        assertThat(nextAttempt(t.jobId())).isEqualTo(T0.plusSeconds(3600));
        assertThat(count(t.jobId())).isEqualTo(1);
    }

    // ---- MAP 실패의 세대 확인 ----

    @Test
    @DisplayName("MAP 실패: 세대 네 컬럼을 읽은 경우(seen 있음)는 기록하고, seen 이 없으면 횟수를 올리지 않는다")
    void mapFailureRecordedOnlyWithSeen() throws Exception {
        Trigger t = trigger();
        doThrow(new AiWorkerRepository.RowMappingException(t.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0)), new NullPointerException()))
                .when(repo).pickExpiredRunning(any());
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(count(t.jobId())).as("seen 이 있는 MAP 실패는 기록").isEqualTo(1);

        clock.set(T0.plusSeconds(61));
        doThrow(new AiWorkerRepository.RowMappingException(t.jobId(), null, new NullPointerException())).when(repo).pickExpiredRunning(any());
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(count(t.jobId())).as("seen 이 없으면 현재 행이 pick 가능해도 올리지 않는다").isEqualTo(1);
    }

    // ---- 로그 ----

    @Test
    @DisplayName("3회 최초 도달 시 ERROR 1회, 이후는 샘플링 WARN. 로그에 예외 메시지가 없다")
    void errorLoggedOnceAtThirdFailure() throws Exception {
        Trigger t = trigger();
        poison(t.commentId());
        for (int i = 0; i < 5; i++) {
            worker.runOnce();
            clock.set(clock.instant().plusSeconds(301));
        }
        List<String> errors = appender.list.stream().filter(e -> e.getLevel().toString().equals("ERROR")).map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(errors.stream().filter(m -> m.startsWith("claim 실패 3회 도달"))).hasSize(1);
        assertThat(errors.stream().filter(m -> m.startsWith("claim 실패 3회 도달")).findFirst().orElseThrow()).contains("jobId=" + t.jobId(), "count=3");
        assertThat(appender.list).allSatisfy(e -> assertThat(e.getThrowableProxy()).isNull());
    }

    // ---- 시스템 결함 의심 가드(통합) ----

    @Test
    @DisplayName("서킷이 열렸던 직후에는 탐침 claim 이 poison 에 걸려도 작업별 실패를 기록하지 않는다. 확산 창(10분)이 지나면 기록한다")
    void probeHittingPoisonRightAfterOpenIsNotRecorded() throws Exception {
        Trigger t = trigger();
        doThrow(new DataAccessResourceFailureException("연결 실패")).when(repo).pickExpiredRunning(any());
        for (int i = 0; i < 5; i++) {
            worker.runOnce();
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        org.mockito.Mockito.doCallRealMethod().when(repo).pickExpiredRunning(any());
        poison(t.commentId());

        clock.set(T0.plusSeconds(40)); // 탐침
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(guard.breaker().state()).as("시스템 오류 없이 끝난 탐침은 닫는다").isEqualTo(State.CLOSED);
        assertThat(count(t.jobId())).as("시스템 결함 의심 창 안: 기록하지 않음").isZero();
        assertThat(nextAttempt(t.jobId())).isEqualTo(T0);

        clock.set(T0.plusSeconds(40 + 601));
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(count(t.jobId())).isEqualTo(1);
    }
}
