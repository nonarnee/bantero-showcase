package com.bantero.ai;

import java.time.OffsetDateTime;
import java.util.UUID;

/** claim 한 번의 결과. {@link Claimed} 만 모델 호출로 이어진다. 나머지는 호출 없이 작업이 정리·종료된 경우다. */
public sealed interface ClaimResult {

    /** 점유 성공. {@code attempt} 는 claim 이 올린 시도 번호이며 이후 모든 RUNNING 이탈 UPDATE 의 fencing 값이다. */
    record Claimed(UUID jobId, int attempt, UUID triggerCommentId, UUID agentId, OffsetDateTime leaseUntil) implements ClaimResult {}

    /** 시도 한도 도달로 호출 없이 종료: QUEUED → FAILED(ATTEMPTS_EXHAUSTED, B1 정리, 정상 경로에서는 0건이 기대값), 만료된 RUNNING → FAILED(LEASE_EXPIRED). */
    record Cleaned(UUID jobId) implements ClaimResult {}

    /** 호출 전 취소(트리거 삭제). */
    record Cancelled(UUID jobId) implements ClaimResult {}

    /** 한도 도달로 FAILED(BUDGET_LIMIT). */
    record BudgetLimited(UUID jobId) implements ClaimResult {}

    record Empty() implements ClaimResult {}
}
