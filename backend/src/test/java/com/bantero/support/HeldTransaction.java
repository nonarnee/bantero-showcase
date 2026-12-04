package com.bantero.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 락 시험 도구. 외부 트랜잭션이 action 이 잡은 락을 쥔 채 {@link #release()} 까지 열려 있다. action 에는 서비스 메서드나 JdbcClient 호출을 넣는다
 * (둘 다 이 트랜잭션에 합류한다). 락 모드는 다른 연결에서 NOWAIT 탐침({@link #probe})으로 확인하고, 대기는 pg_stat_activity 로 확인한다.
 */
public final class HeldTransaction implements AutoCloseable {

    public static final String GRANTED = "granted";
    public static final String LOCK_NOT_AVAILABLE = "55P03";

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicReference<Throwable> actionError = new AtomicReference<>();
    private final Future<Void> done;

    public HeldTransaction(PlatformTransactionManager tm, ExecutorService pool, Runnable action) throws Exception {
        done = pool.submit(() -> {
            new TransactionTemplate(tm).executeWithoutResult(status -> {
                try {
                    action.run();
                } catch (RuntimeException | Error e) {
                    actionError.set(e);
                    throw e; // 롤백
                } finally {
                    held.countDown();
                }
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("락을 쥔 외부 트랜잭션이 중단됐어요(롤백).", e);
                }
            });
            return null;
        });
        assertThat(held.await(15, TimeUnit.SECONDS)).as("락을 쥘 때까지 기다림").isTrue();
        if (actionError.get() != null) {
            throw new AssertionError("락을 쥐는 호출이 실패했어요.", actionError.get());
        }
    }

    public void release() throws Exception {
        release.countDown();
        done.get(30, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws Exception {
        release();
    }

    /**
     * 다른 연결에서 `select 1 from table where id = ? for MODE nowait`. 락을 얻으면 {@link #GRANTED}, 아니면 SQLState(55P03 = 충돌).
     * 행이 없으면 시험이 잘못된 것이므로 예외다. mode 와 table 은 시험 코드의 상수만 받는다.
     */
    public static String probe(DataSource ds, String table, UUID id, String mode) throws SQLException {
        assertThat(table).isIn("comments", "ai_reply_jobs");
        assertThat(mode).isIn("key share", "share", "no key update", "update");
        try (Connection c = ds.getConnection(); var st = c.prepareStatement("select 1 from " + table + " where id = ? for " + mode + " nowait")) {
            st.setObject(1, id);
            try (var rs = st.executeQuery()) {
                assertThat(rs.next()).as("탐침 대상 행이 있어야 한다: %s %s", table, id).isTrue();
                return GRANTED;
            }
        } catch (SQLException e) {
            if (LOCK_NOT_AVAILABLE.equals(e.getSQLState())) {
                return e.getSQLState();
            }
            throw e;
        }
    }

    /** 락에서 기다리는 세션 중 쿼리 텍스트에 fragment 가 든 것이 나타날 때까지(sleep 으로 순서를 가정하지 않는다). */
    public static void awaitBlocked(JdbcClient jdbc, String fragment) throws Exception {
        awaitBlocked(jdbc, fragment, 1);
    }

    /** 위와 같되 그런 세션이 minCount 개 이상 동시에 기다릴 때까지(여러 트랜잭션이 같은 락에 줄을 선 경쟁을 만들 때). */
    public static void awaitBlocked(JdbcClient jdbc, String fragment, int minCount) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            Long n = jdbc.sql("""
                    select count(*) from pg_stat_activity
                    where wait_event_type = 'Lock' and datname = current_database() and query ilike :q
                    """).param("q", "%" + fragment + "%").query(Long.class).single();
            if (n >= minCount) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("'" + fragment + "' 문장이 락에서 " + minCount + "개 대기하는 모습이 나타나지 않았어요.");
    }
}
