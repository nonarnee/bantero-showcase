package com.bantero.seed;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SeedDataTest {

    @Test
    @DisplayName("시드 게시글 id 는 README 의 curl 절차가 쓰는 고정값이다(seed_key 에서 결정적으로 만든다)")
    void postIdMatchesReadme() {
        assertThat(SeedData.idOf(SeedData.POST_KEY)).isEqualTo(UUID.fromString("474bd73f-e258-32a5-a8c7-fc1a0b664f5c"));
    }

    @Test
    @DisplayName("목업 구조: 작성자 5명, 댓글 21개, 삭제 2개(c15·c19), seed_key·id 가 모두 서로 다르다")
    void shapeMatchesMock() {
        assertThat(SeedData.ACTORS).hasSize(5);
        assertThat(SeedData.COMMENTS).hasSize(21);
        assertThat(SeedData.COMMENTS.stream().filter(SeedData.SeedComment::deleted).map(SeedData.SeedComment::key).toList())
                .containsExactly("comment:c15", "comment:c19");
        assertThat(new HashSet<>(SeedData.COMMENTS.stream().map(SeedData.SeedComment::key).toList())).hasSize(21);
        assertThat(new HashSet<>(SeedData.COMMENTS.stream().map(c -> SeedData.idOf(c.key())).toList())).hasSize(21);
    }

    @Test
    @DisplayName("삽입 순서 = 선언 순서: 부모는 항상 자식보다 먼저 나오고 minute 은 엄격히 증가한다(부모 우선 삽입 전제)")
    void parentsComeFirstAndMinutesIncrease() {
        List<SeedData.SeedComment> all = SeedData.COMMENTS;
        for (int i = 0; i < all.size(); i++) {
            var c = all.get(i);
            if (c.parentKey() != null) {
                int parentIndex = indexOf(all, c.parentKey());
                assertThat(parentIndex).as(c.key() + " 의 부모 " + c.parentKey()).isNotNegative().isLessThan(i);
                assertThat(all.get(parentIndex).minute()).isLessThan(c.minute());
            }
            if (i > 0) {
                assertThat(c.minute()).isGreaterThan(all.get(i - 1).minute());
            }
        }
        // 마지막 댓글(게시글 + 30 + 240분)이 게시글 나이(300분)보다 어려서 모든 시드 시각이 과거다.
        assertThat(SeedData.FIRST_COMMENT_GAP_MINUTES + all.get(all.size() - 1).minute()).isLessThan(SeedData.POST_AGE_MINUTES);
    }

    private static int indexOf(List<SeedData.SeedComment> all, String key) {
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).key().equals(key)) {
                return i;
            }
        }
        return -1;
    }
}
