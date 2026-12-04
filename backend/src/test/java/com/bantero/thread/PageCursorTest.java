package com.bantero.thread;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bantero.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 커서 코덱의 형식과 거절 규칙(계약 §3.2, RT-25). DB 가 필요 없다. */
class PageCursorTest {

    private static final UUID POST = UUID.fromString("00000000-0000-0000-0000-0000000000b1");
    private static final String SCOPE = PageCursor.rootsScope(POST, "ALL");
    private static final UUID ID = UUID.fromString("80000000-0000-0000-0000-000000000001");

    private static String b64(String raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertInvalid(String cursor) {
        assertThatThrownBy(() -> PageCursor.decode(cursor, SCOPE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INVALID_CURSOR"));
    }

    @Test
    @DisplayName("마이크로초가 그대로 왕복한다")
    void roundTripKeepsMicroseconds() {
        Instant at = Instant.parse("2026-01-01T00:00:00.123456Z");
        PageCursor decoded = PageCursor.decode(new PageCursor(at, ID).encode(SCOPE), SCOPE);
        assertThat(decoded.createdAt()).isEqualTo(at);
        assertThat(decoded.id()).isEqualTo(ID);
    }

    @Test
    @DisplayName("같은 밀리초의 서로 다른 마이크로초는 서로 다른 커서가 된다")
    void sameMillisecondDifferentCursors() {
        Instant a = Instant.parse("2026-01-01T00:00:00.123001Z");
        Instant b = Instant.parse("2026-01-01T00:00:00.123002Z");
        assertThat(new PageCursor(a, ID).encode(SCOPE)).isNotEqualTo(new PageCursor(b, ID).encode(SCOPE));
    }

    @Test
    @DisplayName("scope 분리(ADR 0002): 다른 원댓글의 답글 커서, 원댓글 커서↔답글 scope, 다른 게시글·필터 커서는 서로 쓸 수 없고 같은 scope 에서는 통과한다")
    void scopesAreIsolated() {
        UUID rootA = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
        UUID rootB = UUID.fromString("00000000-0000-0000-0000-0000000000c2");
        UUID otherPost = UUID.fromString("00000000-0000-0000-0000-0000000000b2");
        PageCursor c = new PageCursor(Instant.parse("2026-01-01T00:00:00.000001Z"), ID);

        String repliesOfA = c.encode(PageCursor.repliesScope(rootA));
        assertThat(PageCursor.decode(repliesOfA, PageCursor.repliesScope(rootA))).isEqualTo(c);
        assertThatThrownBy(() -> PageCursor.decode(repliesOfA, PageCursor.repliesScope(rootB))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PageCursor.decode(repliesOfA, SCOPE)).isInstanceOf(ApiException.class);

        String roots = c.encode(SCOPE);
        assertThatThrownBy(() -> PageCursor.decode(roots, PageCursor.repliesScope(rootA))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PageCursor.decode(roots, PageCursor.rootsScope(otherPost, "ALL"))).isInstanceOf(ApiException.class);
        for (String kind : new String[] {"HUMAN", "AI"}) {
            assertThatThrownBy(() -> PageCursor.decode(roots, PageCursor.rootsScope(POST, kind))).isInstanceOf(ApiException.class);
        }
        assertThat(PageCursor.decode(roots, SCOPE)).isEqualTo(c);
    }

    @Test
    @DisplayName("거절: 깨진 값, 다른 버전, 음수, 잘못된 uuid, 필드 수, 너무 긴 값, 다른 scope")
    void rejectsInvalid() {
        assertInvalid("!!!");
        assertInvalid(b64("v2." + SCOPE + ".1." + ID));
        assertInvalid(b64("v1." + SCOPE + ".-1." + ID));
        assertInvalid(b64("v1." + SCOPE + ".abc." + ID));
        assertInvalid(b64("v1." + SCOPE + ".1.not-a-uuid"));
        assertInvalid(b64("v1." + SCOPE + ".1." + UUID.fromString("abcdef00-0000-0000-0000-000000000001").toString().toUpperCase()));
        assertInvalid(b64("v1." + SCOPE + ".1"));
        assertInvalid(b64("v1." + SCOPE + ".1." + ID + ".extra"));
        assertInvalid(b64("V1." + SCOPE + ".1." + ID));
        assertInvalid("");
        assertInvalid(b64("v1." + SCOPE + ".99999999999999999999." + ID));
        assertInvalid("A".repeat(201));
        String other = new PageCursor(Instant.EPOCH, ID).encode(PageCursor.rootsScope(POST, "HUMAN"));
        assertInvalid(other);
        assertInvalid(new PageCursor(Instant.EPOCH, ID).encode(PageCursor.repliesScope(ID)));
    }
}
