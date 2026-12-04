package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 허용 origin 설정값 검증. DB·컨텍스트 없이 시험한다. */
class CorsConfigTest {

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:5173", "http://127.0.0.1:5173", "http://localhost", "http://127.0.0.1:80"})
    @DisplayName("루프백 http origin 은 통과")
    void accepts(String origin) {
        assertThat(CorsConfig.validated(List.of(origin))).containsExactly(origin);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "*", "http://*", "https://localhost:5173", "http://example.com", "http://localhost:5173/", "http://localhost:5173/x",
            "http://LOCALHOST:5173", "http://localhost:", "http://localhost:123456", "http://[::1]:5173", "http://0.0.0.0:5173",
            "http://localhost.evil.com", "http://localhost@evil.com", "null", " http://localhost:5173", ""})
    @DisplayName("와일드카드·외부 도메인·https·경로·후행 슬래시·대문자·공백은 거절하고 메시지에 값을 담지 않는다")
    void rejects(String origin) {
        assertThatThrownBy(() -> CorsConfig.validated(List.of("http://localhost:5173", origin)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("evil");
    }

    /** 실제 앱처럼 Boot 의 ApplicationConversionService(콤마 분리 등)를 쓴다. 없으면 컨텍스트 러너는 콤마를 나누지 않는다. */
    private static ApplicationContextRunner bootLikeRunner() {
        return new ApplicationContextRunner()
                .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
                .withUserConfiguration(CorsConfig.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "http://example.com", "https://localhost:5173", "http://localhost:5173/"})
    @DisplayName("설정 경로(프로퍼티 → 생성자)에서도 잘못된 값이면 컨텍스트가 뜨지 않는다 — validated() 호출 연결을 지키는 시험")
    void contextFailsOnBadProperty(String origin) {
        bootLikeRunner()
                .withPropertyValues("bantero.cors.allowed-origins=" + origin)
                .run(ctx -> assertThat(ctx).hasFailed().getFailure().rootCause().hasMessageContaining("bantero.cors.allowed-origins")
                        .hasMessageNotContaining("example"));
    }

    @Test
    @DisplayName("설정 경로: 콤마 목록(원소 앞뒤 공백은 Boot 변환이 제거)과 빈 값·미설정은 통과한다")
    void contextAcceptsListAndEmpty() {
        bootLikeRunner()
                .withPropertyValues("bantero.cors.allowed-origins=http://localhost:5173,http://127.0.0.1:5173")
                .run(ctx -> assertThat(ctx).hasNotFailed());
        bootLikeRunner()
                .withPropertyValues("bantero.cors.allowed-origins=http://localhost:5173, http://127.0.0.1:5173")
                .run(ctx -> assertThat(ctx).hasNotFailed());
        bootLikeRunner()
                .withPropertyValues("bantero.cors.allowed-origins=")
                .run(ctx -> assertThat(ctx).hasNotFailed());
        bootLikeRunner().run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("빈 목록은 통과(CORS 매핑을 등록하지 않는다)")
    void emptyIsAllowed() {
        assertThatCode(() -> CorsConfig.validated(List.of())).doesNotThrowAnyException();
    }
}
