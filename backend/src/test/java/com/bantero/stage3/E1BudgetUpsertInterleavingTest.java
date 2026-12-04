package com.bantero.stage3;

import static com.bantero.support.HeldTransaction.awaitBlocked;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import com.bantero.support.RawSession.Outcome;
import com.bantero.support.Stage3CandidateDatabaseTest;
import java.time.LocalDate;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 실험 E1: 계약 stage3-api-db.md §3.1.3 의 예산 조건부 upsert (a)·(d) 에서, 같은 행을 두 트랜잭션이 경쟁할 때 **대기하던 후발자가 선행자 커밋 뒤 ON CONFLICT 의 WHERE 를
 * 최신 행 버전으로 다시 평가하는가**(PostgreSQL READ COMMITTED). 평가하지 않으면 한도를 넘는 UPDATE 가 나가 CHECK(23514)에 걸린다.
 * 이것은 설계 가정의 확인 실험이며 운영 코드·계약을 바꾸지 않는다. 두 세션은 별도 연결이고, 후발자가 락에서 기다리는 것을 pg_stat_activity 로 확인한 뒤 선행자를 커밋·롤백한다.
 * 결론은 "이 PostgreSQL 17.11 에서 이 문장 형태에 대해" 로 한정한다(다른 버전·다른 문장 형태·다중 행은 확인하지 않았다).
 */
class E1BudgetUpsertInterleavingTest extends Stage3CandidateDatabaseTest {

    /** 계약 §3.1.3 (a): 등록 시 예약. 영향 행 1 이면 성공, 0 이면 한도 도달. */
    private static final String A_RESERVE = """
            insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls)
            select cast(? as date), 1, 0, cast(? as integer) where cast(? as integer) > 0
            on conflict (budget_date_utc) do update
               set reserved_calls = ai_daily_budgets.reserved_calls + 1
             where ai_daily_budgets.reserved_calls + ai_daily_budgets.consumed_calls < ai_daily_budgets.limit_calls
            """;

    /** 계약 §3.1.3 (d): 재시도·복구의 예약+소비. */
    private static final String D_CONSUME = """
            insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls)
            select cast(? as date), 0, 1, cast(? as integer) where cast(? as integer) > 0
            on conflict (budget_date_utc) do update
               set consumed_calls = ai_daily_budgets.consumed_calls + 1
             where ai_daily_budgets.reserved_calls + ai_daily_budgets.consumed_calls < ai_daily_budgets.limit_calls
            """;

    private static final LocalDate DAY = LocalDate.of(2026, 10, 30);

    @Autowired DataSource dataSource;

    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    private void seedRow(int reserved, int consumed, int limit) {
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values (:d, :r, :c, :l)")
                .param("d", DAY).param("r", reserved).param("c", consumed).param("l", limit).update();
    }

    private String state() {
        return jdbc.sql("select 'reserved=' || reserved_calls || ',consumed=' || consumed_calls || ',limit=' || limit_calls from ai_daily_budgets where budget_date_utc = :d")
                .param("d", DAY).query(String.class).optional().orElse("(행 없음)");
    }

    /** 선행자 A 가 sqlA 를 실행해 커밋하지 않은 채 두고, 후발자 B 가 sqlB 를 실행해 대기하는 것을 확인한 뒤 finishA 를 한다. B 의 결과를 돌려준다. */
    private Outcome race(Observations log, String labelA, String sqlA, String labelB, String sqlB, boolean commitA, int limit) throws Exception {
        try (RawSession a = new RawSession("세션A", dataSource, log); RawSession b = new RawSession("세션B", dataSource, log)) {
            Outcome first = a.update(labelA, sqlA, DAY, limit, limit);
            assertThat(first.failed()).as("선행자 실행").isFalse();
            Future<Outcome> second = pool.submit(() -> b.update(labelB, sqlB, DAY, limit, limit));
            awaitBlocked(jdbc, "on conflict");
            assertThat(second.isDone()).as("후발자는 선행자가 끝나기 전에 락에서 대기한다").isFalse();
            log.note("세션B 가 락에서 대기 중임을 pg_stat_activity 로 확인(wait_event_type=Lock)");
            if (commitA) {
                a.commit();
            } else {
                a.rollback();
            }
            Outcome result = second.get(15, TimeUnit.SECONDS);
            b.commit();
            log.note("최종 상태: " + state());
            return result;
        }
    }

    @Test
    @DisplayName("E1-1: 행 r=29,c=0,limit=30 에서 (a)가 (a)를 기다린 뒤 — 후발자는 WHERE 를 다시 평가해 0행(한도 도달)이다")
    void e1_1_reserveRaceAtBoundary() throws Exception {
        Observations log = new Observations("E1-1");
        seedRow(29, 0, 30);
        log.note("초기 상태: " + state());
        Outcome b = race(log, "(a) 예약", A_RESERVE, "(a) 예약", A_RESERVE, true, 30);
        assertThat(b.failed()).as("SQLState=%s", b.sqlState()).isFalse();
        assertThat(b.rows()).as("후발자 영향 행").isEqualTo(0);
        assertThat(state()).isEqualTo("reserved=30,consumed=0,limit=30");
    }

    @Test
    @DisplayName("E1-2: 행이 없고 limit=1 인 첫 행 생성 경쟁 — 선행자가 INSERT 한 뒤 후발자는 충돌 분기의 WHERE 로 0행(한도 도달)이다")
    void e1_2_firstRowRaceLimitOne() throws Exception {
        Observations log = new Observations("E1-2");
        log.note("초기 상태: " + state());
        Outcome b = race(log, "(a) 예약(첫 행 INSERT)", A_RESERVE, "(a) 예약(충돌 대기)", A_RESERVE, true, 1);
        assertThat(b.failed()).as("SQLState=%s %s", b.sqlState(), b.message()).isFalse();
        assertThat(b.rows()).as("후발자 영향 행").isEqualTo(0);
        assertThat(state()).isEqualTo("reserved=1,consumed=0,limit=1");
    }

    @Test
    @DisplayName("E1-3: 행이 없고 limit=30 인 첫 행 생성 경쟁 — 후발자는 충돌 분기에서 1행 갱신(둘 다 성공, r=2)")
    void e1_3_firstRowRaceNormalLimit() throws Exception {
        Observations log = new Observations("E1-3");
        log.note("초기 상태: " + state());
        Outcome b = race(log, "(a) 예약(첫 행 INSERT)", A_RESERVE, "(a) 예약(충돌 대기)", A_RESERVE, true, 30);
        assertThat(b.failed()).isFalse();
        assertThat(b.rows()).isEqualTo(1);
        assertThat(state()).isEqualTo("reserved=2,consumed=0,limit=30");
    }

    @Test
    @DisplayName("E1-4: 선행자가 첫 행을 INSERT 하고 롤백하면 대기하던 후발자가 새 행을 INSERT 한다(1행, r=1)")
    void e1_4_firstRowRaceRollback() throws Exception {
        Observations log = new Observations("E1-4");
        log.note("초기 상태: " + state());
        Outcome b = race(log, "(a) 예약(첫 행 INSERT)", A_RESERVE, "(a) 예약(대기)", A_RESERVE, false, 30);
        assertThat(b.failed()).isFalse();
        assertThat(b.rows()).isEqualTo(1);
        assertThat(state()).isEqualTo("reserved=1,consumed=0,limit=30");
    }

    @Test
    @DisplayName("E1-5: 행 r=29,c=0,limit=30 에서 (d)가 (d)를 기다린 뒤 — 후발자는 WHERE 를 다시 평가해 0행이다")
    void e1_5_consumeRaceAtBoundary() throws Exception {
        Observations log = new Observations("E1-5");
        seedRow(29, 0, 30);
        log.note("초기 상태: " + state());
        Outcome b = race(log, "(d) 소비", D_CONSUME, "(d) 소비", D_CONSUME, true, 30);
        assertThat(b.failed()).isFalse();
        assertThat(b.rows()).isEqualTo(0);
        assertThat(state()).isEqualTo("reserved=29,consumed=1,limit=30");
    }

    @Test
    @DisplayName("E1-6: 행 r=29,c=0,limit=30 에서 (a)가 선행하고 (d)가 대기 — 서로 다른 문장 사이에서도 0행이다")
    void e1_6_reserveThenConsumeAtBoundary() throws Exception {
        Observations log = new Observations("E1-6");
        seedRow(29, 0, 30);
        log.note("초기 상태: " + state());
        Outcome b = race(log, "(a) 예약", A_RESERVE, "(d) 소비", D_CONSUME, true, 30);
        assertThat(b.failed()).isFalse();
        assertThat(b.rows()).isEqualTo(0);
        assertThat(state()).isEqualTo("reserved=30,consumed=0,limit=30");
    }
}
