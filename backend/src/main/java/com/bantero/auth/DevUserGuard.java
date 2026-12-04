package com.bantero.auth;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;

/**
 * 개발 사용자 제공자를 켜도 되는 환경인지 부팅 때 확인한다(계약 §7, CEO 2026-10-29).
 * 위험한 상태는 "개발 사용자가 켜진 채 공개 주소에 바인딩되는 것"이다. 프로파일 이름은 보안 경계가 아니라서(환경변수로 켤 수 있다)
 * 최종 방어선은 <b>최종 Environment 의 {@code server.address} 가 루프백인지</b> 검사하는 것이고, 프로파일 검사는 실수를 줄이는 보조 장치다.
 * 이 검증은 {@link LoopbackBindingGuard}(BeanFactoryPostProcessor)가 DataSource·Flyway 보다 먼저 한 번 실행하고,
 * {@link DevCurrentUserProvider} 생성자가 이중 방어로 다시 실행한다(계약 §7 개정 2026-11-25).
 */
final class DevUserGuard {

    static final String PROFILE = "local";
    /** DNS 조회 없이 해석되는 값만: IPv6(콜론 포함) 또는 숫자·점으로만 된 IPv4 표기. 16진 문자만의 호스트명(face 등)은 해당하지 않는다. */
    private static final Pattern IP_LITERAL = Pattern.compile("[0-9a-fA-F]*:[0-9a-fA-F:.]*|[0-9]+(\\.[0-9]+){0,3}");

    private DevUserGuard() {}

    /** 위반하면 {@link IllegalStateException}. 메시지에 사용자 ID 등 설정 값을 담지 않는다. */
    static void verify(Environment env) {
        verifyProfiles(env);
        verifyLoopback(env.getProperty("server.address"));
    }

    /** 유효 프로파일(active 가 비면 default)이 정확히 {@code local} 하나여야 한다. */
    private static void verifyProfiles(Environment env) {
        String[] active = env.getActiveProfiles();
        Set<String> effective = Set.copyOf(Arrays.asList(active.length > 0 ? active : env.getDefaultProfiles()));
        if (!effective.equals(Set.of(PROFILE))) {
            throw new IllegalStateException("개발 사용자 제공자는 'local' 프로파일 단독으로만 켤 수 있어요(활성 프로파일 수: " + effective.size() + ").");
        }
    }

    private static void verifyLoopback(String address) {
        if (address == null || address.isBlank()) {
            throw new IllegalStateException("개발 사용자 제공자는 server.address 가 루프백이어야 해요(비어 있으면 모든 인터페이스에 바인딩된다).");
        }
        if (!isNumericLoopback(address)) {
            throw new IllegalStateException("개발 사용자 제공자는 server.address 가 숫자 루프백 주소(127.0.0.1, ::1 등)여야 해요.");
        }
    }

    /**
     * 공통 판정({@link LoopbackBindingGuard} 와 함께 쓴다): 숫자로 표현된 루프백 주소만 참이다.
     * DNS·hosts 조회 없이 해석되는 표기(IPv6 는 콜론 포함, IPv4 는 숫자·점)만 받는다. {@code localhost} 같은 이름은 해석 결과에 의존하므로 거절한다
     * (계약 §7 개정 2026-11-25). IPv4-mapped {@code ::ffff:127.0.0.1} 은 127.0.0.1 로 해석된다. 실제 웹 서버 바인딩은 기본값 127.0.0.1 의 경우만
     * {@code AnonymousHttpSmokeTest} 가 확인한다(다른 루프백 표기의 실제 바인딩은 시험하지 않았다).
     */
    static boolean isNumericLoopback(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        String a = address.trim();
        if (!IP_LITERAL.matcher(a).matches()) {
            return false; // 호스트 이름(localhost 포함)은 해석 결과를 믿을 수 없다.
        }
        try {
            // 숫자 리터럴이면 DNS 조회가 일어나지 않는다. 패턴은 통과하지만 리터럴이 아닌 값(예: 127.0.0.256)은 JDK 가 이름 조회로 넘길 수 있다
            // (이 동작은 PR B 이전부터 있었고, 이름 조회 결과가 루프백이 아니면 거절된다).
            return InetAddress.getByName(a).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
