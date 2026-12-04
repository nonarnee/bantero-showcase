package com.bantero.auth;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.Environment;

/**
 * {@code local} 이 아닌 모든 프로파일(프로파일 없음·{@code default} 포함)의 부팅 가드(ADR 0014 결정 8, 계약 §7 개정 R6, 백엔드 PR-1(b-1)).
 * 프로파일 허용목록이 아니라 "local 이 아니면 전부" 검사한다. 보안 속성의 기본값은 {@code application.properties}(jar 안)에 두고,
 * 환경변수·명령행으로 덮어쓴 <b>최종 값</b>을 여기서 검사해 하나라도 어긋나면 기동을 거절한다(CEO 결정 2026-12-03: 이 조합을 "코드 기본값"으로 본다).
 *
 * <p>{@link LoopbackBindingGuard} 가 루프백 주소 검사 <b>뒤에</b> 부른다(BeanFactoryPostProcessor, DataSource·Flyway 보다 먼저).
 * 빈을 조회하거나 만들지 않고 {@link Environment} 만 읽는다. 거절 메시지에는 속성 이름만 담고 설정 값은 담지 않는다.
 *
 * <p>검사 항목: 바인딩 주소 {@code 127.0.0.1}(PR-1(b-2)), 공개 URL 형식, 세션 쿠키 보안 속성({@code __Host-} 접두사 요건 포함), 세션 유휴 시간, 세션 영속화 끔, 쿠키 전용 세션 추적,
 * 프록시 전달 헤더는 {@code 127.0.0.1} 에서만 신뢰, CORS 허용 origin 빈 값, 개발 사용자 설정 부재.
 * <b>R6 의 메일 발송 설정 검사는 아직 없다</b>(메일은 PR-1(c) 범위). (c) 병합 전에는 비로컬 배포를 하지 않는다(계약 §7 "PR-1(b-1) 구현 상태").
 * "local 동시 활성 금지" 는 local 이 켜지면 {@link DevUserGuard} 의 단독 규칙이 이미 막으므로 여기서 다시 검사하지 않는다.
 */
final class NonLocalBootGuard {

    static final String PUBLIC_URL = "bantero.public-url";
    static final String SESSION_COOKIE_NAME = "__Host-bantero_sid";
    /** Tomcat RemoteIpValve 는 값에 '/' 가 있으면 CIDR 로 해석한다(정규식 이스케이프가 필요 없다). */
    static final String TRUSTED_PROXY_CIDR = "127.0.0.1/32";
    /** 신뢰 프록시({@link #TRUSTED_PROXY_CIDR})와 같은 주소. 다른 루프백(::1·127.0.0.2)에 바인딩하면 프록시 접속이 신뢰 범위 밖이라 모든 요청 IP 가 프록시로 보인다. */
    static final String BIND_ADDRESS = "127.0.0.1";
    static final Duration MAX_IDLE = Duration.ofMinutes(30);

    /** https + 소문자 ASCII 호스트(국제화 도메인은 punycode) + 선택 포트. 경로·후행 슬래시·쿼리·프래그먼트·사용자 정보·대문자는 고쳐 주지 않고 거절한다. */
    private static final Pattern PUBLIC_ORIGIN = Pattern.compile(
            "https://[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*(?::([1-9][0-9]{0,4}))?");

    private NonLocalBootGuard() {}

    /** 위반하면 {@link IllegalStateException}. 메시지에 설정 값을 담지 않는다. */
    static void verify(Environment env) {
        try {
            check(Binder.get(env));
        } catch (BindException e) {
            // 형식이 맞지 않는 값(예: 맵 자리에 스칼라)은 Boot 의 바인딩 실패 분석기가 값을 출력할 수 있어, 속성 이름만 담아 다시 던진다(원인 미첨부).
            throw reject(e.getName() + " 값을 해석할 수 없어요.");
        }
    }

    private static void check(Binder binder) {
        // 루프백 여부는 LoopbackBindingGuard 가 먼저 봤다. 비로컬은 그중 127.0.0.1 하나만(CEO 결정 2026-12-03, PR-1(b-2)): 로그인 지연의 IP 키가 실제 클라이언트 IP 여야 한다.
        requireEquals(string(binder, "server.address"), BIND_ADDRESS, "server.address");
        verifyPublicUrl(string(binder, PUBLIC_URL));

        requireEquals(string(binder, "server.servlet.session.cookie.name"), SESSION_COOKIE_NAME, "server.servlet.session.cookie.name");
        requireTrue(binder, "server.servlet.session.cookie.secure");
        requireTrue(binder, "server.servlet.session.cookie.http-only");
        requireEqualsIgnoreCase(string(binder, "server.servlet.session.cookie.same-site"), "lax", "server.servlet.session.cookie.same-site");
        // __Host- 접두사는 Path=/ 이고 Domain 이 없어야 브라우저가 받는다. 만료 시각(Max-Age)이 있으면 브라우저를 닫아도 남는다.
        requireEquals(string(binder, "server.servlet.session.cookie.path"), "/", "server.servlet.session.cookie.path");
        requireAbsent(binder, "server.servlet.session.cookie.domain");
        requireAbsent(binder, "server.servlet.session.cookie.max-age");
        requireAbsent(binder, "server.servlet.session.cookie.partitioned");
        verifyIdleTimeout(string(binder, "server.servlet.session.timeout"));
        requireFalse(binder, "server.servlet.session.persistent");
        verifyTrackingModes(binder);

        requireEqualsIgnoreCase(string(binder, "server.forward-headers-strategy"), "native", "server.forward-headers-strategy");
        requireEquals(string(binder, "server.tomcat.remoteip.internal-proxies"), TRUSTED_PROXY_CIDR, "server.tomcat.remoteip.internal-proxies");
        requireAbsent(binder, "server.tomcat.remoteip.trusted-proxies");

        // 쉼표 목록과 색인 표기([0]) 모두 잡도록 목록으로 읽는다.
        if (binder.bind("bantero.cors.allowed-origins", Bindable.listOf(String.class)).orElse(List.of()).stream().anyMatch(o -> !o.isBlank())) {
            throw reject("bantero.cors.allowed-origins 는 local 이 아닌 프로파일에서 비워야 해요(같은 출처 배포).");
        }
        if (!binder.bind("bantero.dev-user", Bindable.mapOf(String.class, String.class)).orElse(Map.of()).isEmpty()) {
            throw reject("bantero.dev-user.* 는 local 프로파일에서만 둘 수 있어요(local 이 아닌 프로파일에서는 비워야 해요).");
        }
    }

    private static void verifyPublicUrl(String value) {
        if (value == null) {
            throw reject(PUBLIC_URL + " 가 없어요. local 이 아닌 프로파일에서는 https://<호스트>[:포트] 형식의 공개 URL 이 필요해요.");
        }
        var m = PUBLIC_ORIGIN.matcher(value);
        // 기본 포트 443 을 적으면 브라우저가 보내는 Origin(기본 포트 생략)과 문자열이 달라진다(PR-1(b-2) 의 Origin 비교).
        if (!m.matches() || (m.group(1) != null && (Integer.parseInt(m.group(1)) > 65535 || Integer.parseInt(m.group(1)) == 443))) {
            throw reject(PUBLIC_URL + " 는 https://<소문자 호스트>[:포트] 형식만 허용해요(경로·후행 슬래시·쿼리·사용자 정보 없음, 기본 포트 443 은 적지 않음).");
        }
    }

    private static void verifyIdleTimeout(String value) {
        Duration timeout;
        try {
            // Boot 와 같은 해석: 단위 없는 숫자는 초(server.servlet.session.timeout 의 기본 단위).
            timeout = value == null ? null : DurationStyle.detectAndParse(value, ChronoUnit.SECONDS);
        } catch (IllegalArgumentException e) {
            timeout = null;
        }
        if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(MAX_IDLE) > 0) {
            throw reject("server.servlet.session.timeout 은 0 보다 크고 30분 이하여야 해요.");
        }
    }

    private static void verifyTrackingModes(Binder binder) {
        Set<String> modes = binder.bind("server.servlet.session.tracking-modes", Bindable.setOf(String.class)).orElse(Set.of())
                .stream().map(s -> s.trim().toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
        if (!modes.equals(Set.of("COOKIE"))) {
            throw reject("server.servlet.session.tracking-modes 는 cookie 하나여야 해요(URL 세션 금지).");
        }
    }

    /** 공백만 있는 값은 없는 것으로 본다. 그 밖의 값은 다듬지 않는다(앞뒤 공백이 있으면 요구값과 다른 것으로 거절). */
    private static String string(Binder binder, String name) {
        String v = binder.bind(name, String.class).orElse(null);
        return v == null || v.isBlank() ? null : v;
    }

    private static void requireEquals(String actual, String expected, String name) {
        if (!expected.equals(actual)) {
            throw reject(name + " 값이 local 이 아닌 프로파일의 요구값과 달라요.");
        }
    }

    private static void requireEqualsIgnoreCase(String actual, String expected, String name) {
        if (actual == null || !expected.equalsIgnoreCase(actual)) {
            throw reject(name + " 값이 local 이 아닌 프로파일의 요구값과 달라요.");
        }
    }

    private static void requireTrue(Binder binder, String name) {
        if (!Boolean.TRUE.equals(bool(binder, name))) {
            throw reject(name + " 는 true 여야 해요.");
        }
    }

    private static void requireFalse(Binder binder, String name) {
        if (!Boolean.FALSE.equals(bool(binder, name))) {
            throw reject(name + " 는 false 여야 해요.");
        }
    }

    private static Boolean bool(Binder binder, String name) {
        String v = string(binder, name);
        if ("true".equalsIgnoreCase(v)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(v)) {
            return Boolean.FALSE;
        }
        return null; // 없거나 해석할 수 없는 값은 요구값과 다른 것으로 본다(fail-closed).
    }

    private static void requireAbsent(Binder binder, String name) {
        if (string(binder, name) != null) {
            throw reject(name + " 는 local 이 아닌 프로파일에서 비워야 해요.");
        }
    }

    private static IllegalStateException reject(String message) {
        return new IllegalStateException(message);
    }
}
