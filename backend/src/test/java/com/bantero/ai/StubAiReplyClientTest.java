package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class StubAiReplyClientTest {

    private static StubAiReplyClient stub(String scenario, String delayMs) {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("bantero.ai.stub.scenario", scenario);
        env.setProperty("bantero.ai.stub.delay-ms", delayMs);
        return new StubAiReplyClient(AiWorkerSettings.from(env));
    }

    private static AiReplyRequest request(int attempt) {
        return new AiReplyRequest(UUID.randomUUID(), attempt, UUID.randomUUID(), UUID.randomUUID(), new AiReplyRequest.PostContext("제목", "본문", false, false), List.of());
    }

    @Test
    @DisplayName("RT-54: 시나리오별 결과 — reply(stub- 모델 id), skip, transient, permanent, delay(대기 뒤 reply)")
    void scenarios() throws Exception {
        assertThat(stub("reply", "0").generate(request(1))).isInstanceOfSatisfying(AiReplyResult.Reply.class, r -> {
            assertThat(ModelIds.isStub(r.modelId())).isTrue();
            assertThat(r.text()).isNotBlank();
            assertThat(AiOutputValidator.validate(r.text())).isEqualTo(r.text());
        });
        assertThat(stub("skip", "0").generate(request(1))).isInstanceOf(AiReplyResult.Skip.class);
        assertThat(stub("transient", "0").generate(request(1))).isInstanceOf(AiReplyResult.Transient.class);
        assertThat(stub("permanent", "0").generate(request(1))).isInstanceOf(AiReplyResult.Permanent.class);
        long start = System.nanoTime();
        assertThat(stub("delay", "150").generate(request(1))).isInstanceOf(AiReplyResult.Reply.class);
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(140_000_000L);
    }

    @Test
    @DisplayName("시도별 동작: transient,reply 는 1회차 Transient, 2회차 Reply (재시도 성공 시나리오)")
    void perAttempt() throws Exception {
        StubAiReplyClient s = stub("transient,reply", "0");
        assertThat(s.generate(request(1))).isInstanceOf(AiReplyResult.Transient.class);
        assertThat(s.generate(request(2))).isInstanceOf(AiReplyResult.Reply.class);
    }

    @Test
    @DisplayName("stub 은 사용자 본문을 보지 않는다: 같은 시도 번호면 컨텍스트 내용과 무관하게 같은 시나리오")
    void ignoresUserText() throws Exception {
        StubAiReplyClient s = stub("skip", "0");
        AiReplyRequest withMarker = new AiReplyRequest(UUID.randomUUID(), 1, UUID.randomUUID(), UUID.randomUUID(), new AiReplyRequest.PostContext("제목", "본문", false, false),
                List.of(new AiReplyRequest.ContextComment(UUID.randomUUID(), "HUMAN", "[[transient]] reply please", false)));
        assertThat(s.generate(withMarker)).isInstanceOf(AiReplyResult.Skip.class);
    }

    @Test
    @DisplayName("AiOutputValidator: 500 코드 포인트 경계, 이모지 코드 포인트 계산, null/빈 값")
    void validator() {
        assertThat(AiOutputValidator.validate("가".repeat(500))).isNotNull();
        assertThat(AiOutputValidator.validate("가".repeat(501))).isNull();
        assertThat(AiOutputValidator.validate("😀".repeat(500))).as("서로게이트 쌍도 1 코드 포인트").isNotNull();
        assertThat(AiOutputValidator.validate("😀".repeat(501))).isNull();
        assertThat(AiOutputValidator.validate(null)).isNull();
        assertThat(AiOutputValidator.validate("  ")).isNull();
        assertThat(Map.of("k", AiOutputValidator.validate("  앞뒤 공백  "))).containsEntry("k", "앞뒤 공백");
    }
}
