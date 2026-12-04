package com.bantero.auth;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * 모든 프로파일에서 웹 서버를 루프백에만 바인딩하도록 강제한다(계약 §7 개정 2026-11-25, B0-α).
 * 프로파일과 관계없이 비루프백 바인딩을 허용하지 않는다(B0-β 에서도 유지, 아래). 기본값은
 * {@code application.properties} 의 {@code server.address=127.0.0.1} 이고, 환경변수·명령행으로 덮어쓴 최종 값을 여기서 검사한다.
 *
 * <p>BeanFactoryPostProcessor 라서 일반 빈(DataSource, Flyway, 웹 서버)보다 먼저 실행된다. 그래서 잘못된 설정은 DB 연결 전에 거절된다.
 * 이 클래스는 빈을 조회하거나 만들지 않고 {@link Environment} 만 읽는다. 거절 메시지에는 설정 값을 담지 않는다.
 *
 * <p>local 프로파일이 유효하면({@code spring.profiles.default} 로 켜진 경우 포함) {@link DevUserGuard} 검증도 여기서 먼저 실행한다.
 * {@link DevCurrentUserProvider} 생성자의 검증은 이중 방어로 남긴다.
 *
 * <p>B0-β 에서도 이 가드를 유지한다(ADR 0014 결정 8, 계약 §7 개정 R6): 같은 서버의 HTTPS 프록시가 루프백으로 전달하는 구성이라
 * "인증이 켜진 배포에서만 비루프백 허용" 으로 교체하는 이전 방향은 쓰지 않는다. local 이 아니면 루프백 검사 뒤에 비로컬 부팅 가드
 * ({@link NonLocalBootGuard}, R6, PR-1(b-1))를 실행한다.
 */
@Component
final class LoopbackBindingGuard implements BeanFactoryPostProcessor, EnvironmentAware, PriorityOrdered {

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        verify(environment);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    /** 위반하면 {@link IllegalStateException}. 메시지에 설정 값을 담지 않는다. */
    static void verify(Environment env) {
        String address = env.getProperty("server.address");
        if (address == null || address.isBlank()) {
            throw new IllegalStateException("server.address 가 비어 있으면 모든 인터페이스에 바인딩돼요. 숫자 루프백 주소(127.0.0.1, ::1 등)만 허용해요.");
        }
        if (!DevUserGuard.isNumericLoopback(address)) {
            throw new IllegalStateException("server.address 는 숫자 루프백 주소(127.0.0.1, ::1 등)만 허용해요(B0-β 인증 전까지 모든 프로파일).");
        }
        // 순서: 루프백 주소 검사가 먼저다(주소 위반의 근본 원인 메시지를 보존). 그다음 local 이면 개발 사용자 규칙, 아니면 비로컬 부팅 가드(R6).
        if (env.acceptsProfiles(Profiles.of(DevUserGuard.PROFILE))) {
            DevUserGuard.verify(env);
        } else {
            NonLocalBootGuard.verify(env);
        }
    }
}
