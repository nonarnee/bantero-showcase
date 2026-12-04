package com.bantero.ai;

import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.comment.CommentBody;
import com.bantero.comment.CommentCreateService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * RT-40(40건 동시 등록·한도 30·첫 행 생성 경쟁)과 RT-51(같은 키 동시 재전송 + 트리거). 서비스를 여러 스레드에서 직접 호출해 실제 커밋·대기를 만든다.
 * 한계: 한 번의 실행이며 PostgreSQL READ COMMITTED 에서의 관찰이다. 교착 부재의 증명이 아니다(워커가 없다).
 */
class AiTriggerConcurrencyTest extends AiApiTestBase {

    @Autowired CommentCreateService service;

    private List<CommentCreateService.Result> runConcurrently(List<UUID> keys, String text) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(keys.size());
        CyclicBarrier barrier = new CyclicBarrier(keys.size());
        try {
            List<Future<CommentCreateService.Result>> futures = new ArrayList<>();
            for (UUID key : keys) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return service.create(HUMAN, POST_1, key, CommentBody.parse(text), nasaRoot);
                }));
            }
            List<CommentCreateService.Result> results = new ArrayList<>();
            for (var f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("RT-40: 서로 다른 키 40건 동시 트리거(한도 30, 첫 예산 행 생성 경쟁 포함) → 작업 30, NOT_SCHEDULED 10, reserved=30, 댓글 40개 모두 저장")
    void fortyConcurrentTriggersWithLimit30() throws Exception {
        assertThat(count("select count(*) from ai_daily_budgets")).isZero();
        List<UUID> keys = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            keys.add(UUID.randomUUID());
        }
        List<CommentCreateService.Result> results = runConcurrently(keys, "동시 트리거");
        long queued = results.stream().filter(r -> "QUEUED".equals(r.aiReply().status())).count();
        long notScheduled = results.stream().filter(r -> "NOT_SCHEDULED".equals(r.aiReply().status())).count();
        assertThat(queued).isEqualTo(30);
        assertThat(notScheduled).isEqualTo(10);
        assertThat(count("select count(*) from ai_reply_jobs")).isEqualTo(30);
        assertThat(count("select reserved_calls from ai_daily_budgets")).isEqualTo(30);
        assertThat(count("select consumed_calls from ai_daily_budgets")).isZero();
        assertThat(count("select count(*) from comments where body = '동시 트리거'")).isEqualTo(40);
        assertThat(count("select count(*) from ai_daily_budgets")).as("예산 행은 하루 하나").isEqualTo(1);
    }

    @Test
    @DisplayName("RT-51: 같은 키 8건 동시 재전송 + 트리거 → 최초 1건만 생성, 작업 1·예약 +1, 나머지는 같은 jobId 의 재생")
    void sameKeyConcurrentResend() throws Exception {
        UUID key = UUID.randomUUID();
        List<CommentCreateService.Result> results = runConcurrently(java.util.Collections.nCopies(8, key), "동시 재전송");
        assertThat(results.stream().filter(CommentCreateService.Result::created).count()).isEqualTo(1);
        assertThat(count("select count(*) from ai_reply_jobs")).isEqualTo(1);
        assertThat(count("select reserved_calls from ai_daily_budgets")).isEqualTo(1);
        assertThat(count("select count(*) from comments where body = '동시 재전송'")).isEqualTo(1);
        UUID jobId = jdbc.sql("select id from ai_reply_jobs").query(UUID.class).single();
        assertThat(results).allSatisfy(r -> {
            assertThat(r.aiReply().jobId()).isEqualTo(jobId);
            assertThat(r.aiReply().status()).isEqualTo("QUEUED");
        });
    }
}
