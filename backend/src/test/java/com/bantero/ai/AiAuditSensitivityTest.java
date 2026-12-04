package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ADR 0008 최종 승인 전 추가 검증 B: 감사 {@link #assertAudit}(I1~I5·I7)가 슬롯 정산 오류(이중 예약 해제·이중 소비·예약 해제 누락)를 어디까지 탐지하는지의 <b>민감도</b>.
 * 운영 동작 시험이 아니다: 운영 claim 으로 정상 상태를 만든 뒤 예산 행을 SQL 로 일부러 틀어 감사가 실패하는지(탐지) 통과하는지(미탐지)를 기록한다.
 * <b>I6(슬롯당 정산 1회)은 슬롯별 이벤트 원장이 스키마에 없어 직접 감사할 수 없다.</b> I1·I4·I5 는 날짜별·전체 합계 수준의 간접 확인이며, 아래 "미탐지" 시험이 그 한계를 재현한다.
 * 운영 코드 변이(이중 해제·이중 소비·해제 누락)에서 어느 시험이 어떻게 실패하는지는 변이 검증 보고에 따로 기록한다.
 * <p>"탐지" 시험은 SQL 로 직접 훼손한 상태를 감사가 잡는다는 정의에 가까운 단언이라 감사 도구가 약해지는 것을 막는 회귀 장치일 뿐, 운영 코드 변이를 잡는 능력의 증거가 아니다.
 * "미탐지" 시험은 현재 스키마(attempt 별 날짜·슬롯 이벤트 원장 없음)의 한계를 재현한다. 감사나 스키마가 개선돼 이 오류를 탐지하게 되면 이 시험은 실패하며, 그때는 한계가 해소된 것이므로 시험을 갱신한다.
 */
class AiAuditSensitivityTest extends AiConcurrencyTestBase {

    private static final LocalDate DAY1 = LocalDate.parse("2026-11-01");
    private static final LocalDate DAY2 = LocalDate.parse("2026-11-02");

    private void damage(String sql, LocalDate d) {
        assertThat(jdbc.sql(sql).param("d", d).update()).isEqualTo(1);
    }

    private void assertDetected(String label, String invariant) {
        assertThatThrownBy(() -> assertAudit(label)).as(label).isInstanceOf(AssertionError.class).hasMessageContaining(invariant);
    }

    @Test
    @DisplayName("탐지: 예약 해제 누락(작업은 취소돼 예약이 NULL 인데 예산의 reserved 는 그대로) → I4(예산 행 기준)")
    void missingReleaseIsDetectedByI4() throws Exception {
        Trigger a = trigger();
        trigger(); // 예약 2
        deleteComment(a.commentId());
        assertThat(claimer.claim()).isInstanceOf(ClaimResult.Cancelled.class); // 정상: 예약 해제 1 → (1,0)
        assertAudit("정상 상태");
        damage("update ai_daily_budgets set reserved_calls = reserved_calls + 1 where budget_date_utc = :d", day(T0)); // 해제 누락을 재현: reserved 가 1 더 남음
        assertDetected("해제 누락", "I4");
    }

    @Test
    @DisplayName("탐지: 이중 예약 해제(예산의 reserved 가 작업이 쥔 예약 수보다 적음) → I4(예산 행 기준)")
    void doubleReleaseIsDetectedByI4() throws Exception {
        Trigger a = trigger();
        trigger();
        deleteComment(a.commentId());
        claimer.claim();
        assertAudit("정상 상태");
        damage("update ai_daily_budgets set reserved_calls = reserved_calls - 1 where budget_date_utc = :d", day(T0)); // 이중 해제를 재현: reserved 가 1 덜 남음
        assertDetected("이중 해제", "I4");
    }

    @Test
    @DisplayName("탐지: 이중 소비(소비 합이 attempt 합보다 큼) → I5")
    void doubleConsumeIsDetectedByI5() throws Exception {
        trigger();
        claimOne();
        assertAudit("정상 상태");
        damage("update ai_daily_budgets set consumed_calls = consumed_calls + 1 where budget_date_utc = :d", day(T0));
        assertDetected("이중 소비", "I5");
    }

    @Test
    @DisplayName("오류가 아님(감사 한계와 무관): 같은 날짜의 이중 해제와 해제 누락은 날짜별 카운터에서 서로 상쇄돼 최종 상태가 정상과 같다 — 상태 감사는 최종 상태만 보므로 통과하는 것이 맞다(아래 '미탐지' 시험과 다른 범주)")
    void sameDateOffsetLeavesCorrectFinalState() throws Exception {
        Trigger a = trigger();
        Trigger b = trigger();
        deleteComment(a.commentId());
        deleteComment(b.commentId());
        claimer.claim();
        claimer.claim(); // 둘 다 정상 취소: reserved 0
        damage("update ai_daily_budgets set reserved_calls = reserved_calls + 1 where budget_date_utc = :d", day(T0)); // 한 작업의 해제 누락
        damage("update ai_daily_budgets set reserved_calls = reserved_calls - 1 where budget_date_utc = :d", day(T0)); // 다른 작업의 이중 해제가 같은 날짜에서 상쇄
        assertThatCode(() -> assertAudit("상쇄 뒤")).doesNotThrowAnyException();
        assertThat(budget(day(T0))).as("최종 예산 상태는 정상과 같다").containsExactly(0, 0);
    }

    @Test
    @DisplayName("미탐지(감사의 한계): 소비가 다른 날짜 행에 잘못 기록돼도(전체 합은 같음) I1·I2·I4·I5·I7 은 모두 통과한다 — 날짜별 소비의 슬롯 단위 정확성(I6)은 직접 감사할 수 없다")
    void consumptionMisattributedAcrossDatesIsNotDetected() throws Exception {
        clock.set(Instant.parse("2026-11-01T23:59:00Z"));
        trigger();
        claimOne(); // DAY1 에서 소비 1
        assertThat(budget(DAY1)).containsExactly(0, 1);
        assertAudit("정상 상태");
        // 소비 한 칸이 DAY2 행에 기록된 것처럼 옮긴다(예: 날짜 계산 오류 변이). 합계는 그대로다.
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values (:d, 0, 1, 30)").param("d", DAY2).update();
        damage("update ai_daily_budgets set consumed_calls = consumed_calls - 1 where budget_date_utc = :d", DAY1);
        assertThatCode(() -> assertAudit("날짜 오기록")).as("현재 감사는 이 오류를 탐지하지 못한다(한계)").doesNotThrowAnyException();
        assertThat(budget(DAY1)).as("실제로는 DAY1 의 소비가 사라졌다").containsExactly(0, 0);
    }

    @Test
    @DisplayName("미탐지(감사의 한계): 서로 다른 날짜에서 이중 소비와 소비 누락이 짝으로 일어나면(소비 합 = attempt 합 유지) I5 가 통과한다")
    void doubleConsumeAndMissedConsumeAcrossDatesCancelInI5() throws Exception {
        clock.set(Instant.parse("2026-11-01T23:59:00Z"));
        trigger();
        ClaimResult.Claimed first = claimOne(); // DAY1 소비 1
        assertThat(complete(first)).isEqualTo(CompletionOutcome.APPLIED); // 완료해 두어야 DAY2 시각에 lease 만료 복구 대상이 되지 않는다
        clock.set(Instant.parse("2026-11-02T00:01:00Z"));
        trigger();
        claimOne(); // DAY2 소비 1
        assertAudit("정상 상태");
        damage("update ai_daily_budgets set consumed_calls = consumed_calls + 1 where budget_date_utc = :d", DAY1); // DAY1 이중 소비
        damage("update ai_daily_budgets set consumed_calls = consumed_calls - 1 where budget_date_utc = :d", DAY2); // DAY2 소비 누락
        assertThatCode(() -> assertAudit("짝 오류")).as("합계가 같아 I5 가 통과한다(한계)").doesNotThrowAnyException();
        assertThat(budget(DAY1)).containsExactly(0, 2);
        assertThat(budget(DAY2)).containsExactly(0, 0);
    }
}
