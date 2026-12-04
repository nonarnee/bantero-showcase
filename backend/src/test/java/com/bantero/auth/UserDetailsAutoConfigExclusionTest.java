package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DatabaseTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * Boot 의 기본 사용자 자동 구성(메모리 사용자 + "generated security password" 로그)이 모든 프로파일에서 꺼져 있다(ADR 0014 PR-1(a), 게이트 10).
 * 시험 전용 속성으로 새 컨텍스트를 만들게 해 부팅 로그 전체를 잡고, 부팅 완료 로그를 양성 대조로 확인한다(캐시된 컨텍스트면 로그가 비어 거짓 통과한다).
 */
class UserDetailsAutoConfigExclusionTest {

    private static final String GENERATED_PASSWORD_LOG = "generated security password";

    static void assertNoGeneratedUser(ApplicationContext context, CapturedOutput output) {
        assertThat(output.getAll()).as("부팅 로그를 실제로 잡았다(양성 대조)").contains("Started ");
        assertThat(output.getAll().toLowerCase()).doesNotContain(GENERATED_PASSWORD_LOG);
        assertThat(context.getBeanNamesForType(UserDetailsService.class)).isEmpty();
        assertThat(context.getBeanNamesForType(AuthenticationManager.class)).isEmpty();
        assertThat(context.getBeanNamesForType(SecurityFilterChain.class)).hasSize(1);
    }

    @Nested
    @ExtendWith(OutputCaptureExtension.class)
    @TestPropertySource(properties = "bantero.test.fresh-context=user-details-default")
    class DefaultProfile extends DatabaseTest {
        @Autowired ApplicationContext context;

        @Test
        @DisplayName("기본 프로파일: 사용자 저장소·인증 관리자 빈이 없고 생성 비밀번호 로그가 없다")
        void noGeneratedUser(CapturedOutput output) {
            assertNoGeneratedUser(context, output);
            assertThat(context.containsBean("apiSecurityFilterChain")).isTrue();
        }
    }

    @Nested
    @ActiveProfiles("local")
    @ExtendWith(OutputCaptureExtension.class)
    @TestPropertySource(properties = "bantero.test.fresh-context=user-details-local")
    class LocalProfile extends DatabaseTest {
        @Autowired ApplicationContext context;

        @Test
        @DisplayName("local: 사용자 저장소·인증 관리자 빈이 없고 생성 비밀번호 로그가 없다")
        void noGeneratedUser(CapturedOutput output) {
            assertNoGeneratedUser(context, output);
            assertThat(context.containsBean("localSecurityFilterChain")).isTrue();
        }
    }
}
