package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * RT-43 정산표 #27(claim 트랜잭션 중 예외 → 전부 롤백)의 원자성 시험. 실제 PostgreSQL 에서 예산 문장((b) 예약→소비, #5 는 (c) 해제 다음 (d) 새 소비)이
 * <b>성공하고</b> 작업 UPDATE({@code startRunning})까지 실제로 적용된 직후 예외를 던진다. 예산 갱신 이전의 예외는 #27 근거가 아니므로 쓰지 않는다.
 *
 * <p>실패 주입은 운영 코드를 바꾸지 않고 {@code AiWorkerRepository} 스파이로 한다(예산 문장과 작업 UPDATE 는 실제 SQL 이 실행된 뒤 예외를 던진다). 주입 지점에서 같은 스레드의
 * claim 트랜잭션 안에서 예산 행을 읽어, 예산 갱신이 실제로 이미 적용된 상태였음을 확인한다(트랜잭션 안에서만 보이는 값). claim 은 {@code claimer.claim()} 을
 * 직접 불러 실패 기록(F4)이 개입하지 않게 한다. 롤백 뒤에는 작업 행 전체·예산 테이블 전체가 시작 전과 같아야 한다(행이 새로 생겼다면 그 행도 사라져야 한다).
 */
class AiWorkerClaimAtomicityTest extends AiWorkerTestBase {

    @MockitoSpyBean AiWorkerRepository repo;

    private List<Map<String, Object>> budgetTable() {
        return jdbc.sql("select * from ai_daily_budgets order by budget_date_utc").query().listOfRows();
    }


    /** JDBC 배열 컬럼(context_comment_ids)은 객체 동일성으로 비교되므로 값을 문자열로 바꿔 비교한다. */
    private Map<String, String> snap(UUID id) {
        Map<String, String> m = new java.util.TreeMap<>();
        job(id).forEach((k, v) -> m.put(k, String.valueOf(v)));
        return m;
    }

    private static Throwable rootCause(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    /** 실제 {@code startRunning} 을 먼저 실행한 뒤(작업 UPDATE 까지 성공한 상태) 예외를 던진다. 주입 시점의 작업 행·예산은 같은 트랜잭션 안에서 읽어 둔다. */
    private void injectAtStartRunning(UUID jobId, AtomicReference<String> jobInTx, AtomicReference<List<int[]>> inTx, LocalDate... dates) {
        doAnswer(inv -> {
            Object updated = inv.callRealMethod();
            assertThat(updated).as("실제 작업 UPDATE 는 1행 성공").isEqualTo(1);
            jobInTx.set(job(jobId).get("status") + ":" + job(jobId).get("attempt_count") + ":" + job(jobId).get("reserved_budget_date"));
            List<int[]> seen = new ArrayList<>();
            for (LocalDate d : dates) {
                seen.add(budget(d)); // 같은 트랜잭션 안의 읽기: 예산 문장이 이미 적용된 값이 보인다
            }
            inTx.set(seen);
            throw new DataIntegrityViolationException("주입된 작업 UPDATE 실패", new SQLException("injected", "23514"));
        }).when(repo).startRunning(any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any());
    }

    @Test
    @DisplayName("RT-43 #27-A (#4, D=E): (b) 예약→소비가 성공한 뒤 startRunning 이 실패하면 작업 행·attempt·예약 날짜·예산이 모두 시작 전 값으로 롤백된다")
    void rollbackAfterReservedConsumedSameDay() throws Exception {
        Trigger t = trigger();
        Map<String, String> jobBefore = snap(t.jobId());
        List<Map<String, Object>> budgetsBefore = budgetTable();
        assertThat(budget(day(T0))).containsExactly(1, 0);
        assertThat(jobBefore.get("reserved_budget_date")).isNotEqualTo("null");
        AtomicReference<List<int[]>> inTx = new AtomicReference<>();
        AtomicReference<String> jobInTx = new AtomicReference<>();
        injectAtStartRunning(t.jobId(), jobInTx, inTx, day(T0));

        assertThatThrownBy(() -> claimer.claim()).isInstanceOfSatisfying(ClaimFailure.class, f -> {
            assertThat(f.phase()).isEqualTo(ClaimPhase.JOB_UPDATE);
            assertThat(rootCause(f)).isInstanceOf(SQLException.class).hasMessageContaining("injected");
        });

        assertThat(inTx.get()).as("주입 시점에는 (b) 가 이미 적용돼 있었다(트랜잭션 안 값)").hasSize(1);
        assertThat(inTx.get().get(0)).containsExactly(0, 1);
        assertThat(jobInTx.get()).as("주입 시점에는 작업 UPDATE 도 이미 적용돼 있었다(RUNNING, attempt 1, 예약 날짜 NULL)").isEqualTo("RUNNING:1:null");
        assertThat(snap(t.jobId())).as("작업 행 전체").isEqualTo(jobBefore);
        assertThat(attempt(t.jobId())).isZero();
        assertThat(String.valueOf(job(t.jobId()).get("reserved_budget_date"))).isEqualTo(jobBefore.get("reserved_budget_date"));
        assertThat(budget(day(T0))).containsExactly(1, 0);
        assertThat(budgetTable()).as("예산 테이블 전체").isEqualTo(budgetsBefore);

        org.mockito.Mockito.reset(repo); // 주입 해제: 롤백 뒤 같은 작업이 정상 claim 된다(남은 상태 없음)
        ClaimResult.Claimed c = claimOne();
        assertThat(c.jobId()).isEqualTo(t.jobId());
        assertThat(budget(day(T0))).containsExactly(0, 1);
    }

    @Test
    @DisplayName("RT-43 #27-B (#5, D≠E): D 해제 (c) 와 E 새 소비 (d) 가 성공한 뒤 startRunning 이 실패하면 D 예약·E 행(새로 생긴 행 포함)·작업 행이 시작 전으로 롤백된다")
    void rollbackAfterReleaseAndNewConsumeAcrossMidnight() throws Exception {
        Instant d1 = Instant.parse("2026-11-01T23:59:59Z");
        Instant d2 = Instant.parse("2026-11-02T00:00:01Z");
        LocalDate day1 = day(d1);
        LocalDate day2 = day(d2);
        clock.set(d1);
        Trigger t = trigger();
        clock.set(d2);
        Map<String, String> jobBefore = snap(t.jobId());
        List<Map<String, Object>> budgetsBefore = budgetTable();
        assertThat(jobBefore.get("reserved_budget_date")).isEqualTo(day1.toString());
        assertThat(budget(day1)).containsExactly(1, 0);
        assertThat(budgetsBefore).as("E 날짜의 행은 아직 없다").noneMatch(r -> day2.equals(((java.sql.Date) r.get("budget_date_utc")).toLocalDate()));
        AtomicReference<List<int[]>> inTx = new AtomicReference<>();
        AtomicReference<String> jobInTx = new AtomicReference<>();
        injectAtStartRunning(t.jobId(), jobInTx, inTx, day1, day2);

        assertThatThrownBy(() -> claimer.claim()).isInstanceOfSatisfying(ClaimFailure.class, f -> {
            assertThat(f.phase()).isEqualTo(ClaimPhase.JOB_UPDATE);
            assertThat(rootCause(f)).isInstanceOf(SQLException.class).hasMessageContaining("injected");
        });

        assertThat(inTx.get()).as("주입 시점에는 D 해제와 E 소비가 이미 적용돼 있었다").hasSize(2);
        assertThat(inTx.get().get(0)).as("D: 해제됨").containsExactly(0, 0);
        assertThat(inTx.get().get(1)).as("E: 새 행에 소비 1").containsExactly(0, 1);
        assertThat(jobInTx.get()).as("주입 시점에는 작업 UPDATE 도 이미 적용돼 있었다(RUNNING, attempt 1, 예약 날짜 NULL)").isEqualTo("RUNNING:1:null");
        assertThat(snap(t.jobId())).as("작업 행 전체").isEqualTo(jobBefore);
        assertThat(attempt(t.jobId())).isZero();
        assertThat(String.valueOf(job(t.jobId()).get("reserved_budget_date"))).isEqualTo(jobBefore.get("reserved_budget_date"));
        assertThat(budget(day1)).containsExactly(1, 0);
        assertThat(count("select count(*) from ai_daily_budgets where budget_date_utc = '" + day2 + "'")).as("E 행은 롤백으로 사라짐").isZero();
        assertThat(budgetTable()).as("예산 테이블 전체").isEqualTo(budgetsBefore);

        org.mockito.Mockito.reset(repo);
        ClaimResult.Claimed c = claimOne();
        assertThat(c.jobId()).isEqualTo(t.jobId());
        assertThat(budget(day1)).containsExactly(0, 0);
        assertThat(budget(day2)).containsExactly(0, 1);
    }
}
