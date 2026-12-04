package com.bantero.ai;

/**
 * 가짜 AI(D8, CEO 승인). 시나리오는 설정으로만 고르며 사용자 본문 마커나 규칙 엔진은 없다. 시도 번호별로 다르게 둘 수 있다
 * (예: {@code transient,reply} = 1회차 Transient, 2회차 Reply). 본문에 stub 표시를 넣지 않는다(ADR 0009): 구분은 model_id 의 {@code stub-} 접두어다.
 */
public class StubAiReplyClient implements AiReplyClient {

    static final String MODEL_ID = ModelIds.STUB_PREFIX + "reply-v1";
    static final String PROMPT_VERSION = "stub-v1";
    static final String TEXT = "안녕하세요, 개발용 가짜 AI가 남긴 답글이에요.";

    private final AiWorkerSettings settings;

    public StubAiReplyClient(AiWorkerSettings settings) {
        this.settings = settings;
    }

    @Override
    public AiReplyResult generate(AiReplyRequest request) throws InterruptedException {
        return switch (settings.scenarioFor(request.attempt())) {
            case REPLY -> reply();
            case SKIP -> new AiReplyResult.Skip();
            case TRANSIENT -> new AiReplyResult.Transient("STUB_TRANSIENT");
            case PERMANENT -> new AiReplyResult.Permanent("STUB_PERMANENT");
            case DELAY -> {
                Thread.sleep(settings.stubDelayMs());
                yield reply();
            }
        };
    }

    private static AiReplyResult reply() {
        return new AiReplyResult.Reply(TEXT, MODEL_ID, PROMPT_VERSION);
    }
}
