package com.bantero;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

/**
 * {@link UserDetailsServiceAutoConfiguration} 은 모든 프로파일에서 제외한다: 사용자 저장소 빈이 없으면 Boot 가 메모리 사용자와
 * "generated security password" 를 만들어 로그에 남긴다(ADR 0014 PR-1(a), 게이트 10 로그 비노출). 계정은 PR-1(b) 에서 DB 로 구현한다.
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class BanteroApplication {

    public static void main(String[] args) {
        SpringApplication.run(BanteroApplication.class, args);
    }
}
