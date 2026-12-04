package com.bantero.ai;

import com.bantero.thread.ThreadListResponse;
import java.util.List;
import java.util.UUID;

/**
 * 작업 조회 응답(ADR 0009, CEO 승인 2026-11-02). 공개 필드는 이 다섯 개뿐이다: 내부 시도 횟수·lease·모델 메타데이터·내부 실패 코드는 싣지 않는다.
 * {@code resultComment} 는 SUCCEEDED 일 때만 실제 생성된 댓글이고 그 외에는 null 이다. {@code failureCode} 는 FAILED 일 때만 공개 코드다.
 */
public record AiJobView(UUID id, UUID triggerCommentId, String status, ThreadListResponse.CommentView resultComment, String failureCode) {

    /** 진행 중 작업 목록(최대 {@link AiJobService#LIST_LIMIT}개, 최근 생성 순). */
    public record ListResponse(List<AiJobView> items) {}
}
