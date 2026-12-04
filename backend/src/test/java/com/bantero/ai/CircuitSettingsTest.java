package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;

class CircuitSettingsTest {

    @Test
    @DisplayName("enforce=false 는 거부하지 않고 부팅 WARN 한 줄을 남긴다. 기본값(true)에서는 남기지 않는다")
    void warnsWhenEnforceDisabled() {
        Logger logger = (Logger) LoggerFactory.getLogger(CircuitSettings.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            CircuitSettings.from(new MockEnvironment());
            assertThat(appender.list).isEmpty();
            CircuitSettings.from(new MockEnvironment().withProperty("bantero.ai.worker.circuit.enforce", "false"));
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.get(0).getLevel().toString()).isEqualTo("WARN");
            assertThat(appender.list.get(0).getFormattedMessage()).contains("enforce=false", "관찰 전용");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("enforce 기본값은 true(차단). false 는 로그 전용. 그 밖의 값은 부팅 거절. 수치는 CEO 확정 기본값")
    void enforceDefaults() {
        assertThat(CircuitSettings.from(new MockEnvironment()).enforce()).isTrue();
        assertThat(CircuitSettings.from(new MockEnvironment().withProperty("bantero.ai.worker.circuit.enforce", " false ")).enforce()).isFalse();
        assertThatThrownBy(() -> CircuitSettings.from(new MockEnvironment().withProperty("bantero.ai.worker.circuit.enforce", "yes")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("bantero.ai.worker.circuit.enforce");
        CircuitSettings d = CircuitSettings.defaults(true);
        assertThat(d.failureThreshold()).isEqualTo(5);
        assertThat(d.baseOpenMs()).isEqualTo(30_000);
        assertThat(d.maxOpenMs()).isEqualTo(900_000);
        assertThat(d.jitterFraction()).isEqualTo(0.2);
        assertThat(d.spreadJobs()).isEqualTo(3);
        assertThat(d.spreadWindowMs()).isEqualTo(600_000);
    }
}
