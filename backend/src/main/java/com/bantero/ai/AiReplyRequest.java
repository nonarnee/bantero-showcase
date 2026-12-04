package com.bantero.ai;

import java.util.List;
import java.util.UUID;

/**
 * 모델 호출 요청. 시도 번호가 들어가 stub 이 시도별로 다르게 동작할 수 있다. toString 은 본문을 숨긴다(계약 §6).
 *
 * <p>{@code context} 는 <b>실제로 프롬프트에 들어가는 댓글</b>이며(트리거·부모 포함, 중복 없음, 시간순, 최대 10개) 선택이 끝난 값이다
 * ({@link AiRequestAssembler}). 완료 때 {@code context_comment_ids} 에 쓰는 id 는 이 목록에서 파생한다({@link #includedCommentIds()}) — 조회한 댓글 전체가 아니다.
 * {@code truncated} 는 상한 때문에 본문 뒤쪽이 잘렸다는 표시다(계약 §4.2).
 */
public record AiReplyRequest(UUID jobId, int attempt, UUID triggerCommentId, UUID parentCommentId, PostContext post, List<ContextComment> context) {

    public record PostContext(String title, String body, boolean titleTruncated, boolean bodyTruncated) {
        @Override
        public String toString() {
            return "PostContext[titleTruncated=" + titleTruncated + ", bodyTruncated=" + bodyTruncated + "]";
        }
    }

    public record ContextComment(UUID id, String authorKind, String body, boolean truncated) {
        @Override
        public String toString() {
            return "ContextComment[id=" + id + ", authorKind=" + authorKind + ", truncated=" + truncated + "]";
        }
    }

    /** 프롬프트에 실제로 포함된 댓글 id(트리거·부모 포함, 시간순). */
    public List<UUID> includedCommentIds() {
        return context.stream().map(ContextComment::id).toList();
    }

    @Override
    public String toString() {
        return "AiReplyRequest[jobId=" + jobId + ", attempt=" + attempt + ", contextSize=" + context.size() + "]";
    }
}
