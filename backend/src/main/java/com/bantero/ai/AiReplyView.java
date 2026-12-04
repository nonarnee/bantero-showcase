package com.bantero.ai;

import java.util.UUID;

/**
 * 등록 응답의 {@code aiReply}(ADR 0009). 응답은 DB 의 실제 작업 상태와 일치해야 한다: {@code status} 는 작업 상태(QUEUED, RUNNING, SUCCEEDED, SKIPPED,
 * CANCELLED, FAILED) 또는 작업이 만들어지지 않은 {@code NOT_SCHEDULED} 이다. {@code reason} 은 FAILED 의 공개 코드 또는 NOT_SCHEDULED 의 BUDGET_LIMIT 이다.
 */
public record AiReplyView(UUID jobId, String status, String reason) {

    public static final String NOT_SCHEDULED = "NOT_SCHEDULED";
    static final String FAILED = "FAILED";
    static final String SUCCEEDED = "SUCCEEDED";

    public static AiReplyView queued(UUID jobId) {
        return new AiReplyView(jobId, "QUEUED", null);
    }

    public static AiReplyView notScheduledBudgetLimit() {
        return new AiReplyView(null, NOT_SCHEDULED, "BUDGET_LIMIT");
    }

    /** 멱등 재생: 작업의 현재 상태. reason 은 FAILED 일 때만 공개 코드이고 나머지는 null. */
    public static AiReplyView of(AiReplyJobRepository.JobRow job) {
        String reason = FAILED.equals(job.status()) ? publicFailureCode(job.failureCode()) : null;
        return new AiReplyView(job.id(), job.status(), reason);
    }

    /** 공개 코드(CEO 승인 2026-10-31): BUDGET_LIMIT 은 그대로, 나머지 내부 코드(미매핑 포함)는 GENERATION_FAILED. 내부 재시도·lease 정보는 노출하지 않는다. */
    static String publicFailureCode(String internal) {
        return "BUDGET_LIMIT".equals(internal) ? "BUDGET_LIMIT" : "GENERATION_FAILED";
    }
}
