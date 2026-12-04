package com.bantero.ai;

/**
 * 모델 호출 결과(계약 §4). {@code code} 는 로그용 고정 문자열이며 공급자 원문 오류를 DB 에 저장하지 않는다(CEO 2026-10-31).
 * 본문이 든 {@link Reply} 의 toString 은 본문을 숨긴다.
 */
public sealed interface AiReplyResult {

    record Reply(String text, String modelId, String promptVersion) implements AiReplyResult {
        @Override
        public String toString() {
            return "Reply[modelId=" + modelId + ", promptVersion=" + promptVersion + "]";
        }
    }

    record Skip() implements AiReplyResult {}

    record Transient(String code) implements AiReplyResult {}

    record Permanent(String code) implements AiReplyResult {}
}
