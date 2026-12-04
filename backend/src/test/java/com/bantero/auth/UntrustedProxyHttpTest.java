package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * {@link SessionCookieHttpTest} 의 프록시 시험에 대한 음성 대조(PR-1(b-1) CTO 조건 C2). Boot 의 internal-proxies 기본값은 127.x 를 포함하므로,
 * 양성 시험만으로는 속성이 무시돼 기본값이 쓰여도 통과한다. 신뢰 범위를 접속 주소(127.0.0.1) 밖의 CIDR 로 바꾸면 전달 헤더가 무시돼야 한다
 * → 속성 이름이 Tomcat 에 실제로 적용되고 CIDR 로 정확히 해석된다는 증거다.
 */
@ActiveProfiles("local")
@TestPropertySource(properties = "server.tomcat.remoteip.internal-proxies=127.0.0.2/32")
@Import(SessionCookieHttpTest.SessionProbe.class)
class UntrustedProxyHttpTest extends HttpSmokeTest {

    @Test
    @DisplayName("신뢰 프록시가 아닌 주소(127.0.0.1 ∉ 127.0.0.2/32)에서 온 X-Forwarded-For·X-Forwarded-Proto 는 무시되고 HSTS 도 붙지 않는다")
    void forwardedHeadersFromUntrustedAddressAreIgnored() throws Exception {
        Response r = http.send("GET", "/api/v1/_test/no-session-probe",
                Map.of("X-Forwarded-For", "203.0.113.9", "X-Forwarded-Proto", "https"), null);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains("remote=127.0.0.1;").contains("secure=false");
        assertThat(r.header("Strict-Transport-Security")).isNull();
    }
}
