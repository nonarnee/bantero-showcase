package com.bantero.ai;

/**
 * 완료 처리 결과(계약 §4.1 N3). 쓰기에 성공한 것은 {@link #APPLIED}·{@link #APPLIED_CANCELLED} 뿐이다.
 * 0행이면 아무것도 쓰지 않고 별도 READ COMMITTED 읽기 전용 트랜잭션으로 진단한 값을 돌려준다. 진단은 INSERT 나 상태 재변경을 하지 않는다.
 */
public enum CompletionOutcome {
    /** 작업 SUCCEEDED + AI 댓글 INSERT 가 한 트랜잭션으로 커밋됐다. */
    APPLIED,
    /** 트리거가 삭제돼 있어 작업을 CANCELLED 로 닫고 결과를 폐기했다. */
    APPLIED_CANCELLED,
    /** Reply 가 아닌 종료 전이(Skip·Transient·Permanent·검증 실패·UNEXPECTED)가 적용됐다. */
    APPLIED_TERMINAL,
    /** 같은 attempt 의 SUCCEEDED 이고 결과 댓글이 있다: 멱등 성공(커밋 응답 유실 뒤 재시도 등). */
    ALREADY_APPLIED,
    /** 더 큰 attempt 로 재점유됐거나 더 새 시도가 성공했다. 내 결과는 버려졌다. */
    SUPERSEDED,
    /** 복구가 {@code FAILED(LEASE_EXPIRED)} 로 먼저 닫았다(attempt 는 그대로). 모델 결과가 소실됐고 성공이 아니다. */
    LOST_TO_RECOVERY,
    /** CANCELLED 로 이미 닫혔다. */
    CLOSED_CANCELLED,
    /** 그 밖의 최종 상태(BUDGET_LIMIT, 다른 FAILED 등)로 이미 닫혔다. */
    CLOSED_OTHER,
    /** Reply 가 아닌 전이의 fencing 0행(쓰기 없이 로그만). */
    FENCED_NOOP,
    /** 불변식 위반(SUCCEEDED 인데 댓글 없음, 같은 attempt 의 RUNNING/QUEUED, 행 없음): ERROR 로그. */
    ANOMALY,
    /** 완료 재시도를 모두 실패했거나 시간 예산을 넘겼다. RUNNING 이 남고 lease 복구에 맡긴다. */
    ABANDONED
}
