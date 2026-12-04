package com.bantero.auth;

import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 로그인 비밀번호 비교(계약 §7 개정 R5, ADR 0014 미결 18). 한 번 부를 때 인코더의 {@code matches} 를 정확히 한 번 부른다
 * (없는 계정·72바이트 초과도 더미 해시로 한 번 비교해 응답 시간으로 계정 존재를 드러내지 않는다).
 *
 * <p>bcrypt 는 72바이트까지만 본다. Spring 의 {@code encode} 는 초과를 거절하지만 {@code matches} 는 잘라서 비교해 {@code true} 를
 * 돌려줄 수 있다(스파이크 실측: 73바이트 입력 vs 앞 72바이트의 해시 = true). 그래서 초과 입력은 실제 해시와 비교하지 않는다.
 */
@Component
@Profile("!local")
class AccountPasswords {

    static final int MAX_BYTES = 72;

    private final PasswordEncoder encoder;
    /** 같은 인코더·같은 비용으로 부팅 때 만든 해시. 어떤 입력과도 맞을 일이 없는 값을 해시한다. */
    private final String dummyHash;

    AccountPasswords(PasswordEncoder encoder) {
        this.encoder = encoder;
        this.dummyHash = encoder.encode("bantero-dummy-password-never-matches");
    }

    /** 계정이 없으면 {@code storedHash} 가 null 이다. */
    boolean matches(String raw, String storedHash) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES || storedHash == null) {
            encoder.matches("bantero-dummy-input", dummyHash);
            return false;
        }
        return encoder.matches(raw, storedHash);
    }
}
