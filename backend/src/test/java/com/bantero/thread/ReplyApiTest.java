package com.bantero.thread;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import com.bantero.support.SqlRecorder;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** GET /api/v1/comments/{rootCommentId}/replies (계약 §3.2, RT-25·32). 실제 PostgreSQL 위에서 HTTP 계층부터 시험한다. */
@AutoConfigureMockMvc
class ReplyApiTest extends DatabaseTest {

    private static final UUID LOW = UUID.fromString("7fffffff-0000-0000-0000-000000000001");
    private static final UUID HIGH = UUID.fromString("80000000-0000-0000-0000-000000000001");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private UUID root;

    @BeforeEach
    void seed() {
        db.baseline();
        root = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "원댓글", "ACTIVE", at(1), null, null);
        SqlRecorder.clear();
    }

    private OffsetDateTime at(long seconds) {
        return T0.plusSeconds(seconds);
    }

    private UUID reply(UUID parent, UUID author, OffsetDateTime createdAt) {
        return db.comment(UUID.randomUUID(), POST_1, author, root, parent, "답글", "ACTIVE", createdAt, null, null);
    }

    private ResultActions replies(UUID rootId, String query) throws Exception {
        return mvc.perform(get("/api/v1/comments/" + rootId + "/replies" + query));
    }

    private JsonNode body(String query) throws Exception {
        return json.readTree(replies(root, query).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private static List<String> ids(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.get("items").forEach(i -> ids.add(i.get("id").asText()));
        return ids;
    }

    private List<String> traverse(int limit) throws Exception {
        List<String> all = new ArrayList<>();
        String cursor = null;
        for (int guard = 0; guard < 200; guard++) {
            JsonNode page = body("?limit=" + limit + (cursor == null ? "" : "&cursor=" + cursor));
            all.addAll(ids(page));
            if (page.get("nextCursor").isNull()) {
                return all;
            }
            cursor = page.get("nextCursor").asText();
        }
        throw new AssertionError("끝나지 않는 순회");
    }

    @Test
    @DisplayName("응답 형태: items 는 스레드 목록의 replies 원소와 같은 Comment, 답글이 없으면 빈 배열과 nextCursor null")
    void shapeAndEmpty() throws Exception {
        replies(root, "").andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty()).andExpect(jsonPath("$.nextCursor").value((Object) null));
        UUID a = reply(root, AI, at(2));
        replies(root, "").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(a.toString()))
                .andExpect(jsonPath("$.items[0].postId").value(POST_1.toString()))
                .andExpect(jsonPath("$.items[0].rootCommentId").value(root.toString()))
                .andExpect(jsonPath("$.items[0].replyToCommentId").value(root.toString()))
                .andExpect(jsonPath("$.items[0].replyToAuthor.kind").value("HUMAN"))
                .andExpect(jsonPath("$.items[0].author.kind").value("AI"))
                .andExpect(jsonPath("$.items[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.items[0].createdAt").value("2026-01-01T00:00:02Z"))
                .andExpect(jsonPath("$.items[0].canDelete").value(false))
                .andExpect(jsonPath("$.nextCursor").value((Object) null));
    }

    @Test
    @DisplayName("스레드 목록의 nextRepliesCursor 를 그대로 받아 이어 읽으면 중복·누락 없이 전체가 된다")
    void continuesFromThreadListCursor() throws Exception {
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            all.add(reply(root, i % 2 == 0 ? AI : HUMAN, at(10 + i)).toString());
        }
        JsonNode threads = json.readTree(mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        JsonNode item = threads.get("items").get(0);
        List<String> collected = new ArrayList<>();
        item.get("replies").forEach(r -> collected.add(r.get("id").asText()));
        assertThat(collected).hasSize(20);

        JsonNode rest = body("?cursor=" + item.get("nextRepliesCursor").asText());
        collected.addAll(ids(rest));
        assertThat(collected).containsExactlyElementsOf(all);
        assertThat(rest.get("nextCursor").isNull()).isTrue();
    }

    @Test
    @DisplayName("RT-25: 모든 limit 으로 순회해도 중복·누락 없이 같은 순서")
    void traversalHasNoDuplicatesOrGaps() throws Exception {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            expected.add(reply(root, AI, at(10 + i)).toString());
        }
        for (int limit : new int[] {1, 2, 3, 6, 7, 8}) {
            assertThat(traverse(limit)).as("limit=%d", limit).containsExactlyElementsOf(expected);
        }
    }

    @Test
    @DisplayName("nextCursor: 정확히 limit 개면 null, limit+1 개면 마지막 반환 항목 기준")
    void nextCursorBoundary() throws Exception {
        UUID r1 = reply(root, AI, at(2));
        UUID r2 = reply(root, AI, at(3));
        assertThat(body("?limit=2").get("nextCursor").isNull()).isTrue();
        reply(root, AI, at(4));
        JsonNode first = body("?limit=2");
        assertThat(ids(first)).containsExactly(r1.toString(), r2.toString());
        assertThat(PageCursor.decode(first.get("nextCursor").asText(), PageCursor.repliesScope(root)).id()).isEqualTo(r2);
    }

    @Test
    @DisplayName("RT-25: 같은 created_at 은 uuid 바이트 순서(최상위 비트 1 포함), 같은 밀리초의 마이크로초도 중복·누락 없음")
    void orderingTiesAndMicroseconds() throws Exception {
        db.comment(HIGH, POST_1, AI, root, root, "답글", "ACTIVE", at(5), null, null);
        db.comment(LOW, POST_1, AI, root, root, "답글", "ACTIVE", at(5), null, null);
        List<String> expected = new ArrayList<>(List.of(LOW.toString(), HIGH.toString()));
        OffsetDateTime base = at(9).withNano(123_000_000);
        for (int i = 1; i <= 3; i++) {
            expected.add(reply(root, AI, base.plusNanos(i * 1000L)).toString());
        }
        assertThat(traverse(1)).containsExactlyElementsOf(expected);
        assertThat(traverse(2)).containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("RT-25: 순차 삽입 조건에서 앞쪽 N개에 조상이 모두 포함된다(부모가 항상 자식보다 앞)")
    void ancestorsPrecedeDescendants() throws Exception {
        UUID p = root;
        List<UUID> chain = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            p = reply(p, i % 2 == 0 ? AI : HUMAN, at(10 + i));
            chain.add(p);
        }
        List<String> order = traverse(2);
        for (int i = 1; i < chain.size(); i++) {
            assertThat(order.indexOf(chain.get(i - 1).toString())).isLessThan(order.indexOf(chain.get(i).toString()));
        }
    }

    @Test
    @DisplayName("삭제된 자리표시자와 삭제된 부모: body null, 작성자 노출, replyToAuthor 는 삭제된 부모 작성자")
    void deletedPlaceholders() throws Exception {
        UUID a = reply(root, HUMAN, at(2));
        UUID d = db.comment(UUID.randomUUID(), POST_1, AI, root, a, null, "DELETED", at(3), at(300), null);
        reply(d, HUMAN, at(4));
        JsonNode items = body("").get("items");
        assertThat(items.get(0).get("replyToAuthor").get("kind").asText()).isEqualTo("HUMAN"); // 원댓글 작성자
        assertThat(items.get(1).get("status").asText()).isEqualTo("DELETED");
        assertThat(items.get(1).get("body").isNull()).isTrue();
        assertThat(items.get(1).get("author").get("kind").asText()).isEqualTo("AI");
        assertThat(items.get(1).get("canDelete").asBoolean()).isFalse();
        // 직접 부모는 삭제된 d(AI)이고 형제 a(HUMAN)나 원댓글(HUMAN)이 아니다.
        assertThat(items.get(2).get("replyToAuthor").get("kind").asText()).isEqualTo("AI");
        assertThat(items.get(1).get("replyToAuthor").get("kind").asText()).isEqualTo("HUMAN");
    }

    @Test
    @DisplayName("부모가 이전 페이지에 있는 답글: 다음 페이지에서 replyToAuthor 가 직접 부모 작성자(종류·이름)로 채워진다")
    void parentOnEarlierPageIsResolved() throws Exception {
        UUID a = reply(root, AI, at(2));                      // 부모: AI "나사"
        UUID b = reply(a, HUMAN, at(3));                      // 깊이 2, 작성자는 부모와 다른 종류
        UUID c = reply(b, AI, at(4));                         // 깊이 3
        JsonNode first = body("?limit=1");
        assertThat(ids(first)).containsExactly(a.toString());

        JsonNode second = body("?limit=2&cursor=" + first.get("nextCursor").asText());
        assertThat(ids(second)).containsExactly(b.toString(), c.toString());
        JsonNode viaA = second.get("items").get(0).get("replyToAuthor");
        assertThat(viaA.get("kind").asText()).isEqualTo("AI");
        assertThat(viaA.get("name").asText()).isEqualTo("나사");
        JsonNode viaB = second.get("items").get(1).get("replyToAuthor");
        assertThat(viaB.get("kind").asText()).isEqualTo("HUMAN");
        assertThat(viaB.get("name").asText()).isEqualTo("주말감자");
    }

    @Test
    @DisplayName("마지막 항목의 커서 이후는 빈 페이지이고 nextCursor 는 null")
    void emptyPageAfterLastItem() throws Exception {
        reply(root, AI, at(2));
        UUID last = reply(root, AI, at(3));
        JsonNode first = body("?limit=1");
        JsonNode second = body("?limit=1&cursor=" + first.get("nextCursor").asText());
        assertThat(ids(second)).containsExactly(last.toString());
        assertThat(second.get("nextCursor").isNull()).isTrue();
        String afterLast = new PageCursor(at(3).toInstant(), last).encode(PageCursor.repliesScope(root));
        JsonNode empty = body("?cursor=" + afterLast);
        assertThat(empty.get("items")).isEmpty();
        assertThat(empty.get("nextCursor").isNull()).isTrue();
    }

    @Test
    @DisplayName("삭제된 원댓글의 답글도 조회된다(자리표시자 스레드)")
    void deletedRootStillListsReplies() throws Exception {
        UUID deletedRoot = db.comment(UUID.randomUUID(), POST_1, AI, null, null, null, "DELETED", at(2), at(300), null);
        UUID a = db.comment(UUID.randomUUID(), POST_1, HUMAN, deletedRoot, deletedRoot, "답글", "ACTIVE", at(3), null, null);
        replies(deletedRoot, "").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(a.toString()))
                .andExpect(jsonPath("$.items[0].replyToAuthor.kind").value("AI"));
    }

    @Test
    @DisplayName("다른 스레드의 답글은 섞이지 않는다")
    void otherThreadsExcluded() throws Exception {
        UUID mine = reply(root, AI, at(2));
        UUID other = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "다른 원댓글", "ACTIVE", at(3), null, null);
        db.comment(UUID.randomUUID(), POST_1, AI, other, other, "다른 답글", "ACTIVE", at(4), null, null);
        assertThat(ids(body(""))).containsExactly(mine.toString());
    }

    @Test
    @DisplayName("쿼리 수: 첫 페이지는 2개(원댓글, 답글), 부모가 이전 페이지에 있는 다음 페이지는 3개이며 답글 수와 무관, 쓰기 없음")
    void queryCounts() throws Exception {
        UUID a = reply(root, AI, at(2));
        reply(a, HUMAN, at(3));
        reply(a, HUMAN, at(4));
        SqlRecorder.clear();
        JsonNode first = body("?limit=1");
        assertThat(SqlRecorder.statements()).hasSize(2);

        SqlRecorder.clear();
        body("?limit=1&cursor=" + first.get("nextCursor").asText());
        assertThat(SqlRecorder.statements()).hasSize(3).allMatch(q -> q.startsWith("select"));
        assertThat(SqlRecorder.statements().get(2)).contains("c1_0.id in (");

        for (int i = 0; i < 15; i++) {
            reply(a, HUMAN, at(20 + i));
        }
        SqlRecorder.clear();
        body("?limit=10&cursor=" + first.get("nextCursor").asText());
        assertThat(SqlRecorder.statements()).hasSize(3);
    }

    @Test
    @DisplayName("다음 페이지 쿼리는 행 값 비교 (created_at, id) > (?, ?) 로 나간다 — JPA 생성 SQL 확인(인덱스 사용은 미검증)")
    void nextPageUsesRowValueComparison() throws Exception {
        reply(root, AI, at(2));
        reply(root, AI, at(3));
        String cursor = body("?limit=1").get("nextCursor").asText();
        SqlRecorder.clear();
        replies(root, "?limit=1&cursor=" + cursor).andExpect(status().isOk());
        assertThat(SqlRecorder.statements()).anyMatch(q -> q.replaceAll("\\s+", "").contains(">(?,?)"));
    }

    @Test
    @DisplayName("입력 검증: limit 0·51·음수·비숫자, 잘못된 루트 형식 → 400 VALIDATION_ERROR(루트 형식 오류는 익명 401), 경계 1·50 과 빈 값은 통과")
    void validatesParameters() throws Exception {
        for (String bad : new String[] {"?limit=0", "?limit=51", "?limit=-1", "?limit=abc"}) {
            replies(root, bad).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        // 형식 오류: 익명은 공개 목록 밖이라 401(PR-1(a) 이관, 기존 400), 체인을 통과한 사용자는 기존대로 400.
        mvc.perform(get("/api/v1/comments/not-a-uuid/replies")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        mvc.perform(get("/api/v1/comments/not-a-uuid/replies").with(user("security-test-user"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        replies(root, "?limit=1").andExpect(status().isOk());
        replies(root, "?limit=50").andExpect(status().isOk());
        replies(root, "?limit=").andExpect(status().isOk());
        replies(root, "?cursor=").andExpect(status().isOk());
    }

    @Test
    @DisplayName("커서 scope: 다른 원댓글의 답글 커서, 원댓글 목록 커서, 깨진 값 → 400 INVALID_CURSOR")
    void rejectsForeignCursors() throws Exception {
        reply(root, AI, at(2));
        reply(root, AI, at(3));
        UUID otherRoot = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "다른 원댓글", "ACTIVE", at(4), null, null);
        db.comment(UUID.randomUUID(), POST_1, AI, otherRoot, otherRoot, "다른 답글", "ACTIVE", at(5), null, null);
        db.comment(UUID.randomUUID(), POST_1, AI, otherRoot, otherRoot, "다른 답글", "ACTIVE", at(6), null, null);

        String mine = body("?limit=1").get("nextCursor").asText();
        replies(root, "?cursor=" + mine).andExpect(status().isOk());

        // 다른 원댓글에서 만든 커서
        replies(otherRoot, "?cursor=" + mine).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));

        // 스레드 목록(원댓글 목록)의 커서
        JsonNode threads = json.readTree(mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads?limit=1")).andReturn().getResponse().getContentAsString());
        String rootsCursor = threads.get("nextCursor").asText();
        replies(root, "?cursor=" + rootsCursor).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));

        // 반대로 답글 커서를 원댓글 목록에 쓰기
        mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads?cursor=" + mine)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));

        replies(root, "?cursor=!!!").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
    }

    @Test
    @DisplayName("404 COMMENT_NOT_FOUND: 없는 ID, 답글 ID. 검증(400)이 404 보다 먼저")
    void notFoundAndOrdering() throws Exception {
        UUID a = reply(root, AI, at(2));
        UUID missing = UUID.randomUUID();
        replies(missing, "").andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("COMMENT_NOT_FOUND"));
        replies(a, "").andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("COMMENT_NOT_FOUND"));
        replies(missing, "?limit=0").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        replies(missing, "?cursor=!!!").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
    }
}
