package com.bantero.stage3;

/**
 * 정산 방식 R 의 SQL 문장(계약 stage3-api-db.md §3.1.3, 실패 코드 제안서 §3). **실험 전용이며 운영 코드가 아니다.**
 * 워커·정산 서비스는 아직 구현하지 않았고, 이 문장들은 설계 가정의 동시성 동작을 PostgreSQL 에서 확인하는 데만 쓴다.
 */
final class RSql {

    private RSql() {}

    /** (a) 등록 시 예약. 영향 행 1 이면 성공, 0 이면 한도 도달. 파라미터: 날짜, 한도, 한도. */
    static final String A_RESERVE = """
            insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls)
            select cast(? as date), 1, 0, cast(? as integer) where cast(? as integer) > 0
            on conflict (budget_date_utc) do update
               set reserved_calls = ai_daily_budgets.reserved_calls + 1
             where ai_daily_budgets.reserved_calls + ai_daily_budgets.consumed_calls < ai_daily_budgets.limit_calls
            """;

    /** (b) 예약 → 소비(같은 날 최초 claim). 파라미터: 날짜. 반드시 1행. */
    static final String B_CONSUME_RESERVED = """
            update ai_daily_budgets set reserved_calls = reserved_calls - 1, consumed_calls = consumed_calls + 1
             where budget_date_utc = ? and reserved_calls > 0
            """;

    /** (c) 해제(호출 전 취소, 날짜 이동). 파라미터: 날짜. 반드시 1행. */
    static final String C_RELEASE = """
            update ai_daily_budgets set reserved_calls = reserved_calls - 1
             where budget_date_utc = ? and reserved_calls > 0
            """;

    /** (d) 재시도·복구·자정 뒤 claim 의 예약+소비. 파라미터: 날짜, 한도, 한도. */
    static final String D_CONSUME = """
            insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls)
            select cast(? as date), 0, 1, cast(? as integer) where cast(? as integer) > 0
            on conflict (budget_date_utc) do update
               set consumed_calls = ai_daily_budgets.consumed_calls + 1
             where ai_daily_budgets.reserved_calls + ai_daily_budgets.consumed_calls < ai_daily_budgets.limit_calls
            """;

    /** 최초 QUEUED 작업(예약 보유). 파라미터: id, agent, trigger, 예약 날짜. */
    static final String INSERT_JOB = """
            insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, created_at, updated_at)
            values (?, ?, ?, 'QUEUED', 0, now(), ?, now(), now())
            """;

    /** claim 의 작업 잠금(pick). 파라미터: id. */
    static final String LOCK_JOB = "select status, attempt_count, reserved_budget_date from ai_reply_jobs where id = ? for no key update";

    /** 최초 claim 성공 전이(R6/R7). 파라미터: id. */
    static final String CLAIM_FIRST = """
            update ai_reply_jobs set status = 'RUNNING', attempt_count = attempt_count + 1, lease_until = now() + interval '90 seconds',
                   reserved_budget_date = null, updated_at = now()
             where id = ? and status = 'QUEUED' and attempt_count = 0
            """;

    /** 최초 claim 이 새 날짜 한도에 막혔을 때 FAILED(BUDGET_LIMIT)(R8). 파라미터: id. */
    static final String FAIL_BUDGET_LIMIT = """
            update ai_reply_jobs set status = 'FAILED', failure_code = 'BUDGET_LIMIT', reserved_budget_date = null, updated_at = now()
             where id = ? and status = 'QUEUED' and attempt_count = 0
            """;

    /** 호출 전 취소(R9). 파라미터: id. */
    static final String CANCEL_QUEUED = """
            update ai_reply_jobs set status = 'CANCELLED', reserved_budget_date = null, updated_at = now()
             where id = ? and status = 'QUEUED' and attempt_count = 0
            """;

    /** fenced 완료(SUCCEEDED). 파라미터: id, attempt. */
    static final String DONE_SUCCEEDED = """
            update ai_reply_jobs set status = 'SUCCEEDED', lease_until = null, updated_at = now()
             where id = ? and status = 'RUNNING' and attempt_count = ?
            """;

    /** fenced 취소(결과 폐기, R25). 파라미터: id, attempt. */
    static final String DONE_CANCELLED = """
            update ai_reply_jobs set status = 'CANCELLED', lease_until = null, updated_at = now()
             where id = ? and status = 'RUNNING' and attempt_count = ?
            """;
}
