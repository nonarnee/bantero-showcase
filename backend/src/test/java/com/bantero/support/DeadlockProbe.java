package com.bantero.support;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 현재 데이터베이스의 교착 누적 횟수({@code pg_stat_database.deadlocks}). 시험 예외에서 40P01 이 안 보이는 것만으로는 부족하다:
 * 서비스가 예외를 분류·재시도로 삼킬 수 있다. 통계는 유휴 세션이 최대 약 1초 간격으로 반영하므로 {@link #settled} 는 세션이 모두 유휴가 된 뒤 읽는다.
 * 컨테이너는 Spring 컨텍스트마다 하나이고 클래스는 순차 실행(maxParallelForks=1, JUnit 병렬 없음)이라 시험 클래스 안에서 전후 차이를 본다.
 */
public final class DeadlockProbe {

    private static final long STATS_FLUSH_WAIT_MS = 1_500;

    private DeadlockProbe() {}

    public static long deadlocks(JdbcClient jdbc) {
        return jdbc.sql("select deadlocks from pg_stat_database where datname = current_database()").query(Long.class).single();
    }

    /** 통계 반영 간격(약 1초)을 지난 뒤의 값. 호출 전에 시험의 모든 스레드가 끝나 있어야 한다. */
    public static long settled(JdbcClient jdbc) throws InterruptedException {
        Thread.sleep(STATS_FLUSH_WAIT_MS);
        return deadlocks(jdbc);
    }
}
