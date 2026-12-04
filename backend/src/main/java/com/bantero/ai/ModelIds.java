package com.bantero.ai;

/**
 * 서버 내부의 공식 모델 식별자 규약(CEO 조건부 승인 2026-10-31). {@code ai_reply_jobs.model_id} 가 {@value #STUB_PREFIX} 로 시작하면
 * 가짜(stub) 생성이고 응답의 {@code Comment.generation} 은 {@code "STUB"} 이 된다. 그렇지 않으면 null 이다.
 * 실제 공급자 모델 id 는 이 접두어로 시작해서는 안 된다. 새 DB 컬럼은 두지 않는다. 본문 접두어로 stub 을 표시하지 않는다(ADR 0009).
 */
public final class ModelIds {

    public static final String STUB_PREFIX = "stub-";

    private ModelIds() {}

    public static boolean isStub(String modelId) {
        return modelId != null && modelId.startsWith(STUB_PREFIX);
    }
}
