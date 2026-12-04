package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 순환 cause 는 MVC 를 거치면 Spring 의 ExceptionHandlerMethodResolver 가 먼저 StackOverflowError 를 내서 이 핸들러에 오지 못한다.
 * 그래서 마지막 방어선인 describe() 를 직접 시험한다.
 */
class GlobalExceptionHandlerDescribeTest {

    @Test
    @DisplayName("순환 cause(A→B→A)에서도 끝나고, 각 예외를 한 번씩만 적는다")
    void cyclicCauseTerminates() {
        RuntimeException a = new IllegalStateException("SENTINEL-a");
        RuntimeException b = new IllegalArgumentException("SENTINEL-b");
        a.initCause(b);
        b.initCause(a);
        String out = Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5), () -> GlobalExceptionHandler.describe(a));
        assertThat(out).contains("IllegalStateException").contains("IllegalArgumentException")
                .doesNotContain("SENTINEL");
        assertThat(out.split("IllegalStateException", -1)).hasSize(2);
    }

    @Test
    @DisplayName("깊은 cause 체인은 상한(10)에서 멈춘다")
    void depthIsCapped() {
        Throwable t = new RuntimeException("end");
        for (int i = 0; i < 50; i++) {
            t = new RuntimeException("n" + i, t);
        }
        assertThat(GlobalExceptionHandler.describe(t).split(" <- ")).hasSizeLessThanOrEqualTo(10);
    }

    @Test
    @DisplayName("메시지는 남기지 않고 클래스·SQLState 만 남긴다")
    void omitsMessages() {
        String out = GlobalExceptionHandler.describe(new RuntimeException("x SENTINEL", new SQLException("Failing row contains SENTINEL", "23514")));
        assertThat(out).contains("java.sql.SQLException[SQLState=23514]").doesNotContain("SENTINEL").doesNotContain("Failing");
    }
}
