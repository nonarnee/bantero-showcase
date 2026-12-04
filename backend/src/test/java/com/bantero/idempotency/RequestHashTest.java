package com.bantero.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.comment.CommentBody;
import com.bantero.comment.NormalizedBody;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RequestHashTest {

    private static final UUID POST = UUID.fromString("00000000-0000-4000-8000-0000000000b1");
    private static final UUID OTHER_POST = UUID.fromString("00000000-0000-4000-8000-0000000000b2");
    private static final UUID PARENT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");

    @Test
    @DisplayName("32바이트이고 같은 입력이면 같다")
    void deterministic() {
        byte[] a = RequestHash.ofComment(POST, b("본문"), PARENT);
        assertThat(a).hasSize(32).isEqualTo(RequestHash.ofComment(POST, b("본문"), PARENT));
    }

    @Test
    @DisplayName("고정값: 직렬화 규칙(길이 접두 + UTF-8)을 코드와 별개로 계산한 값과 비교한다. 규칙이 바뀌면 깨져서 알려 준다")
    void pinnedVectors() {
        var hex = java.util.HexFormat.of();
        assertThat(hex.formatHex(RequestHash.ofComment(POST, b("본문"), null))).isEqualTo("26897a77afcbf0f7766b43364446295f8a320b283b981ad9d5b82b8fc471bd03");
        assertThat(hex.formatHex(RequestHash.ofComment(POST, b("본문"), PARENT))).isEqualTo("cfcbcdda650568135da82cc2f80d154078e6c3acd4a08c6f04d667ea689c8edb");
    }

    @Test
    @DisplayName("게시글·본문·부모 중 하나라도 다르면 다르다")
    void eachFieldMatters() {
        byte[] base = RequestHash.ofComment(POST, b("본문"), PARENT);
        assertThat(RequestHash.ofComment(OTHER_POST, b("본문"), PARENT)).isNotEqualTo(base);
        assertThat(RequestHash.ofComment(POST, b("본문!"), PARENT)).isNotEqualTo(base);
        assertThat(RequestHash.ofComment(POST, b("본문"), null)).isNotEqualTo(base);
        assertThat(RequestHash.ofComment(POST, b("본문"), UUID.randomUUID())).isNotEqualTo(base);
    }

    @Test
    @DisplayName("부모 없음(null)과 본문 조작으로 부모 자리를 흉내 낸 입력은 다르다(필드 경계가 모호하지 않다)")
    void fieldBoundariesAreUnambiguous() {
        // 길이 접두가 없으면 ("a", 부모) 와 ("a<부모 uuid>", 부모 없음) 처럼 이어 붙인 입력이 충돌할 수 있다. 제어 문자는 parse 가 거절하므로 보이는 문자로 시험한다.
        byte[] withParent = RequestHash.ofComment(POST, b("a"), PARENT);
        byte[] forged = RequestHash.ofComment(POST, b("a" + PARENT), null);
        assertThat(forged).isNotEqualTo(withParent);
        assertThat(RequestHash.ofComment(POST, b("ab"), null)).isNotEqualTo(RequestHash.ofComment(POST, b("a"), null));
    }

    private static NormalizedBody b(String s) {
        return CommentBody.parse(s);
    }
}
