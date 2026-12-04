package com.bantero.ai;

/**
 * claim 트랜잭션 안의 단계(F4 설계 §3.2). 예외가 어느 단계에서 났는지로 작업 귀속과 분류가 갈린다.
 * jobId 는 PICK 결과 행이 돌아온 뒤에만 알 수 있다(MAP 은 행 매퍼가 id 를 먼저 읽은 경우에 한한다).
 */
public enum ClaimPhase {
    PICK, MAP, TRIGGER_READ, BUDGET_B, BUDGET_C, BUDGET_D, JOB_UPDATE, COMMIT;

    /** 예산 (b)(c)(d) 단계: 이 단계의 문장은 {@code ai_daily_budgets} 만 건드린다. */
    boolean isBudget() {
        return this == BUDGET_B || this == BUDGET_C || this == BUDGET_D;
    }
}
