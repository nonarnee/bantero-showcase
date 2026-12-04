package com.bantero.auth;

import static com.bantero.support.ConstraintAssertions.CHECK_VIOLATION;
import static com.bantero.support.ConstraintAssertions.FOREIGN_KEY_VIOLATION;
import static com.bantero.support.ConstraintAssertions.UNIQUE_VIOLATION;
import static com.bantero.support.ConstraintAssertions.assertAccepted;
import static com.bantero.support.ConstraintAssertions.assertViolation;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DatabaseTest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;

/** V3 accounts 제약(CEO 승인 SQL sha256 f23eaf44…, PostgreSQL 17.12 사례 이관)과 엔티티 저장. */
class AccountSchemaTest extends DatabaseTest {

    static final UUID HUMAN = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    static final UUID HUMAN_2 = UUID.fromString("00000000-0000-0000-0000-0000000000a3");
    static final UUID AI = UUID.fromString("00000000-0000-0000-0000-0000000000a2");
    static final String HASH = "{bcrypt}$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    @Autowired AccountRepository accounts;

    @BeforeEach
    void actors() {
        jdbc.sql("insert into actors(id, kind, display_name) values (:h, 'HUMAN', 'h'), (:h2, 'HUMAN', 'h2'), (:ai, 'AI', 'ai')")
                .param("h", HUMAN).param("h2", HUMAN_2).param("ai", AI).update();
    }

    private int insert(UUID actor, String kind, String email, String canonical, String hash, String terms) {
        String kindColumn = kind == null ? "" : ", actor_kind";
        String kindValue = kind == null ? "" : ", :kind";
        var spec = jdbc.sql("insert into accounts(actor_id" + kindColumn + ", email, email_canonical, password_hash, terms_version, terms_accepted_at, created_at, password_changed_at)"
                        + " values (:actor" + kindValue + ", :email, :canonical, :hash, :terms, now(), now(), now())")
                .param("actor", actor).param("email", email).param("canonical", canonical).param("hash", hash).param("terms", terms);
        if (kind != null) {
            spec = spec.param("kind", kind);
        }
        return spec.update();
    }

    private int insert(String email, String canonical, String hash, String terms) {
        return insert(HUMAN, null, email, canonical, hash, terms);
    }

    @Test
    @DisplayName("HUMAN 만: AI actor 는 체크(actor_kind)·복합 FK 로 거절, 없는 actor 거절, actor_kind 생략 시 HUMAN")
    void humanOnly() {
        assertViolation(CHECK_VIOLATION, "ck_accounts_actor_kind", () -> insert(AI, "AI", "a@b.c", "a@b.c", HASH, "v1"));
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_accounts_actor", () -> insert(AI, "HUMAN", "a@b.c", "a@b.c", HASH, "v1"));
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_accounts_actor", () -> insert(UUID.randomUUID(), null, "a@b.c", "a@b.c", HASH, "v1"));
        assertAccepted(() -> insert("a@b.c", "a@b.c", HASH, "v1"));
        assertThat(jdbc.sql("select actor_kind from accounts").query(String.class).single()).isEqualTo("HUMAN");
    }

    @Test
    @DisplayName("계정이 있는 actor 는 AI 로 바꾸거나 지울 수 없다(즉시 검사 FK)")
    void actorLockedByAccount() {
        insert("a@b.c", "a@b.c", HASH, "v1");
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_accounts_actor", () -> jdbc.sql("update actors set kind = 'AI' where id = :id").param("id", HUMAN).update());
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_accounts_actor", () -> jdbc.sql("delete from actors where id = :id").param("id", HUMAN).update());
    }

    @Test
    @DisplayName("유일: 정규화 이메일·actor 하나당 계정 하나")
    void unique() {
        insert("a@b.c", "a@b.c", HASH, "v1");
        assertViolation(UNIQUE_VIOLATION, "uq_accounts_email_canonical", () -> insert(HUMAN_2, null, "A@b.c", "a@b.c", HASH, "v1"));
        assertViolation(UNIQUE_VIOLATION, "uq_accounts_actor", () -> insert(HUMAN, null, "x@b.c", "x@b.c", HASH, "v1"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "email|A@B.C|a@b.c|ck_accounts_email_format|false",
            "email|é@b.c|a@b.c|ck_accounts_email_format|true",
            "email|' a@b.c'|a@b.c|ck_accounts_email_format|true",
            "canonical|a@b.c|A@b.c|ck_accounts_email_canonical_format|true",
            "canonical|a@b.c|é@b.c|ck_accounts_email_canonical_format|true",
            "canonical|a@b.c|a b@c.d|ck_accounts_email_canonical_format|true",
            "canonical|a@b.c|a@b@c.d|ck_accounts_email_canonical_format|true",
            "canonical|a@b.c|ab.c|ck_accounts_email_canonical_format|true",
            "canonical|a@b.c|@b.c|ck_accounts_email_canonical_format|true",
            "canonical|a@b.c|a@|ck_accounts_email_canonical_format|true",
    })
    @DisplayName("이메일 형식: 출력 가능한 ASCII·@ 하나·앞뒤 비지 않음, 정규화 결과는 소문자")
    void emailFormat(String column, String email, String canonical, String constraint, boolean rejected) {
        if (rejected) {
            assertViolation(CHECK_VIOLATION, constraint, () -> insert(email, canonical, HASH, "v1"));
        } else {
            assertAccepted(() -> insert(email, canonical, HASH, "v1"));
        }
    }

    @Test
    @DisplayName("길이: 이메일·정규화 결과 254자까지, 255자 거절. 제어문자(탭·DEL) 거절")
    void emailLength() {
        String e254 = "a".repeat(248) + "@y.zzz";
        String e255 = "a".repeat(249) + "@y.zzz";
        assertViolation(CHECK_VIOLATION, "ck_accounts_email_format", () -> insert(e255, "a@b.c", HASH, "v1"));
        assertViolation(CHECK_VIOLATION, "ck_accounts_email_canonical_format", () -> insert("a@b.c", e255, HASH, "v1"));
        assertViolation(CHECK_VIOLATION, "ck_accounts_email_canonical_format", () -> insert("a@b.c", "a\t@b.c", HASH, "v1"));
        assertViolation(CHECK_VIOLATION, "ck_accounts_email_canonical_format", () -> insert("a@b.c", "a\u007f@b.c", HASH, "v1"));
        assertAccepted(() -> insert(e254, e254, HASH, "v1"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "password123",
            "{noop}secret",
            "{bcrypt}",
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy",
            "{bcrypt}$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhW",
            "{argon2}$argon2id$v=19$m=16384,t=2,p=1$abc$def"})
    @DisplayName("비밀번호 해시: {bcrypt} 형식만(평문·{noop}·접두사 없음·짧은 해시·다른 알고리즘 거절)")
    void passwordHashFormat(String hash) {
        assertViolation(CHECK_VIOLATION, "ck_accounts_password_hash_format", () -> insert("a@b.c", "a@b.c", hash, "v1"));
    }

    @Test
    @DisplayName("비밀번호 해시: 실제 인코더 출력·$2b$ 는 통과, 끝 줄바꿈은 거절")
    void encoderOutputAccepted() {
        assertAccepted(() -> insert(HUMAN, null, "a@b.c", "a@b.c", PasswordEncoderFactories.createDelegatingPasswordEncoder().encode("x"), "v1"));
        assertAccepted(() -> insert(HUMAN_2, null, "b@b.c", "b@b.c", HASH.replace("$2a$10$", "$2b$12$"), "v1"));
        jdbc.sql("delete from accounts").update();
        assertViolation(CHECK_VIOLATION, "ck_accounts_password_hash_format", () -> insert("a@b.c", "a@b.c", HASH + "\n", "v1"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"''", "'v 1'", "'v\t1'"})
    @DisplayName("약관 버전: 공백·제어문자 없는 1~64자")
    void termsVersion(String terms) {
        assertViolation(CHECK_VIOLATION, "ck_accounts_terms_version", () -> insert("a@b.c", "a@b.c", HASH, terms));
    }

    @Test
    @DisplayName("약관 버전 64자 통과, 65자 거절")
    void termsLength() {
        assertViolation(CHECK_VIOLATION, "ck_accounts_terms_version", () -> insert("a@b.c", "a@b.c", HASH, "v".repeat(65)));
        assertAccepted(() -> insert("a@b.c", "a@b.c", HASH, "v".repeat(64)));
    }

    @Test
    @DisplayName("엔티티 저장: actor_kind 를 넣지 않아도(insertable=false) DB 기본값 HUMAN, 시각은 마이크로초로 왕복한다")
    void entityRoundTrip() {
        Instant at = Instant.parse("2026-12-03T01:02:03.456789Z");
        UUID id = UUID.randomUUID();
        accounts.saveAndFlush(new Account(id, HUMAN, "A@B.c", "a@b.c", HASH, "beta-2026-12", at, at, at));
        assertThat(jdbc.sql("select actor_kind from accounts where id = :id").param("id", id).query(String.class).single()).isEqualTo("HUMAN");
        Account loaded = accounts.findByEmailCanonical("a@b.c").orElseThrow();
        assertThat(loaded.getPasswordChangedAt()).isEqualTo(at);
        assertThat(loaded.getSuspendedAt()).isNull();
        assertThat(loaded.toString()).doesNotContain("bcrypt").doesNotContain("a@b.c");
        assertThat(jdbc.sql("select password_changed_at from accounts").query(Timestamp.class).single().toInstant()).isEqualTo(at);
    }
}
