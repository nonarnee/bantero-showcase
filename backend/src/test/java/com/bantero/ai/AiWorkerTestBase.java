package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.MutableClock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * ③-a 워커 시험의 공통 기반. 폴링은 끄고({@code auto-poll=false}) 시험이 {@code runOnce()}·claim·complete 빈을 직접 부른다.
 * 시각은 {@link MutableClock}, 모델 호출은 {@link ScriptedClient} 로 통제한다. 호출 timeout 은 1초(차단 시험이 오래 걸리지 않게), 시도 한도 2, backoff 30초.
 */
@TestPropertySource(properties = {"bantero.ai.worker.auto-poll=false", "bantero.ai.call-timeout-ms=1000", "bantero.ai.max-attempts=2",
        "bantero.ai.transient-backoff-seconds=30", "bantero.ai.call-threads=2"})
@Import(AiWorkerTestBase.TestBeans.class)
abstract class AiWorkerTestBase extends AiApiTestBase {

    static final Instant T0 = Instant.parse("2026-11-01T12:00:00Z");

    /** 시험이 응답을 정하는 클라이언트. 호출 기록은 요청 객체(본문 포함)를 그대로 보관한다. */
    static final class ScriptedClient implements AiReplyClient {
        final List<AiReplyRequest> calls = new CopyOnWriteArrayList<>();
        volatile Function<AiReplyRequest, AiReplyResult> script = ScriptedClient::defaultReply;

        static AiReplyResult defaultReply(AiReplyRequest r) {
            return new AiReplyResult.Reply("가짜 답글이에요.", "stub-test", "stub-v1");
        }

        void reset() {
            calls.clear();
            script = ScriptedClient::defaultReply;
        }

        @Override
        public AiReplyResult generate(AiReplyRequest request) {
            calls.add(request);
            return script.apply(request);
        }
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(T0);
        }

        @Bean
        @Primary
        ScriptedClient scriptedClient() {
            return new ScriptedClient();
        }
    }

    @Autowired protected AiReplyWorker worker;
    @Autowired protected AiJobClaimer claimer;
    @Autowired protected AiJobCompleter completer;
    @Autowired protected MutableClock clock;
    @Autowired protected ScriptedClient client;
    @Autowired protected ClaimFailureGuard guard;

    @BeforeEach
    void resetWorkerFixtures() {
        clock.set(T0);
        client.reset();
        guard.reset(); // 서킷·확산 상태는 공유 컨텍스트의 빈이라 시험 사이에 되돌린다
    }

    /** 사람이 나사 원댓글에 답글을 달아 트리거를 만든다(API 경로: 예약과 QUEUED 작업이 같은 트랜잭션에서 생긴다). */
    protected Trigger trigger() throws Exception {
        JsonNode res = sendExpecting(201, UUID.randomUUID(), "질문이에요 " + UUID.randomUUID(), nasaRoot);
        assertThat(res.get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        return new Trigger(UUID.fromString(res.get("comment").get("id").asText()), UUID.fromString(res.get("aiReply").get("jobId").asText()));
    }

    record Trigger(UUID commentId, UUID jobId) {}

    protected Map<String, Object> job(UUID jobId) {
        return jdbc.sql("select * from ai_reply_jobs where id = :id").param("id", jobId).query().singleRow();
    }

    protected String status(UUID jobId) {
        return (String) job(jobId).get("status");
    }

    protected int attempt(UUID jobId) {
        return ((Number) job(jobId).get("attempt_count")).intValue();
    }

    /** {reserved, consumed} (행이 없으면 {0, 0}). */
    protected int[] budget(LocalDate d) {
        return jdbc.sql("select reserved_calls, consumed_calls from ai_daily_budgets where budget_date_utc = :d").param("d", d)
                .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)}).optional().orElse(new int[] {0, 0});
    }

    /** JdbcClient 의 Map 행은 timestamptz 를 java.sql.Timestamp 로 돌려준다. */
    protected static Instant instant(Object timestamp) {
        return ((java.sql.Timestamp) timestamp).toInstant();
    }

    protected static LocalDate day(Instant i) {
        return LocalDate.ofInstant(i, java.time.ZoneOffset.UTC);
    }

    protected long aiCommentsOf(UUID jobId) {
        return count("select count(*) from comments where generated_by_job_id = '" + jobId + "'");
    }

    /** 트리거 삭제(상태 CHECK 를 지키는 직접 UPDATE: 삭제 API 의 락 경로는 2단계 시험이 다룬다). */
    protected void deleteComment(UUID commentId) {
        jdbc.sql("update comments set status = 'DELETED', body = null, deleted_at = clock_timestamp() where id = :id").param("id", commentId).update();
    }

    protected ClaimResult.Claimed claimOne() {
        ClaimResult r = claimer.claim();
        assertThat(r).isInstanceOf(ClaimResult.Claimed.class);
        return (ClaimResult.Claimed) r;
    }
}
