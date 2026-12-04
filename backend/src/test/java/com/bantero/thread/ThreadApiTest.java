package com.bantero.thread;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.POST_2;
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

/** GET /api/v1/posts/{postId}/threads (계약 §3.2·§3.3, RT-15·25). 실제 PostgreSQL 위에서 HTTP 계층부터 시험한다. */
@AutoConfigureMockMvc
class ThreadApiTest extends DatabaseTest {

    private static final UUID LOW = UUID.fromString("7fffffff-0000-0000-0000-000000000001");
    private static final UUID HIGH = UUID.fromString("80000000-0000-0000-0000-000000000001");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void seed() {
        db.baseline();
        SqlRecorder.clear();
    }

    private OffsetDateTime at(long seconds) {
        return T0.plusSeconds(seconds);
    }

    private UUID root(UUID author, OffsetDateTime createdAt) {
        return db.comment(UUID.randomUUID(), POST_1, author, null, null, "원댓글", "ACTIVE", createdAt, null, null);
    }

    private UUID rootWithId(UUID id, UUID author, OffsetDateTime createdAt) {
        return db.comment(id, POST_1, author, null, null, "원댓글", "ACTIVE", createdAt, null, null);
    }

    private UUID reply(UUID root, UUID parent, UUID author, OffsetDateTime createdAt) {
        return db.comment(UUID.randomUUID(), POST_1, author, root, parent, "답글", "ACTIVE", createdAt, null, null);
    }

    private UUID deleted(UUID root, UUID parent, UUID author, OffsetDateTime createdAt) {
        return db.comment(UUID.randomUUID(), POST_1, author, root, parent, null, "DELETED", createdAt, createdAt.plusSeconds(500), null);
    }

    private UUID deletedRoot(UUID author, OffsetDateTime createdAt) {
        return db.comment(UUID.randomUUID(), POST_1, author, null, null, null, "DELETED", createdAt, createdAt.plusSeconds(500), null);
    }

    private ResultActions threads(String query) throws Exception {
        return mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads" + query));
    }

    private JsonNode body(String query) throws Exception {
        return json.readTree(threads(query).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private static List<String> rootIds(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.get("items").forEach(i -> ids.add(i.get("root").get("id").asText()));
        return ids;
    }

    /** limit 으로 끝까지 순회해 모든 원댓글 id 를 모은다. 페이지 수도 센다. */
    private List<String> traverse(String filterQuery, int limit) throws Exception {
        List<String> all = new ArrayList<>();
        String cursor = null;
        for (int guard = 0; guard < 100; guard++) {
            String q = "?limit=" + limit + filterQuery + (cursor == null ? "" : "&cursor=" + cursor);
            JsonNode page = body(q);
            all.addAll(rootIds(page));
            if (page.get("nextCursor").isNull()) {
                return all;
            }
            cursor = page.get("nextCursor").asText();
        }
        throw new AssertionError("끝나지 않는 순회");
    }

    @Test
    @DisplayName("빈 게시글: items 는 빈 배열, nextCursor 는 null, 쿼리는 2개(게시글 확인, 원댓글)")
    void emptyList() throws Exception {
        threads("").andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.nextCursor").value((Object) null));
        assertThat(SqlRecorder.statements()).hasSize(2);
    }

    @Test
    @DisplayName("응답 형태: 필드, 시각 UTC ISO, canDelete=false, 엔티티 필드 비노출")
    void responseShape() throws Exception {
        UUID r = root(HUMAN, at(1));
        UUID a = reply(r, r, AI, at(2));
        threads("").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].root.id").value(r.toString()))
                .andExpect(jsonPath("$.items[0].root.postId").value(POST_1.toString()))
                .andExpect(jsonPath("$.items[0].root.rootCommentId").value((Object) null))
                .andExpect(jsonPath("$.items[0].root.replyToCommentId").value((Object) null))
                .andExpect(jsonPath("$.items[0].root.replyToAuthor").value((Object) null))
                .andExpect(jsonPath("$.items[0].root.author.kind").value("HUMAN"))
                .andExpect(jsonPath("$.items[0].root.author.name").value("주말감자"))
                .andExpect(jsonPath("$.items[0].root.body").value("원댓글"))
                .andExpect(jsonPath("$.items[0].root.status").value("ACTIVE"))
                .andExpect(jsonPath("$.items[0].root.createdAt").value("2026-01-01T00:00:01Z"))
                .andExpect(jsonPath("$.items[0].root.canDelete").value(false))
                .andExpect(jsonPath("$.items[0].replies[0].id").value(a.toString()))
                .andExpect(jsonPath("$.items[0].replies[0].rootCommentId").value(r.toString()))
                .andExpect(jsonPath("$.items[0].replies[0].replyToCommentId").value(r.toString()))
                .andExpect(jsonPath("$.items[0].replies[0].replyToAuthor.kind").value("HUMAN"))
                .andExpect(jsonPath("$.items[0].replies[0].author.kind").value("AI"))
                .andExpect(jsonPath("$.items[0].replies[0].canDelete").value(false))
                .andExpect(jsonPath("$.items[0].replyCount").value(1))
                .andExpect(jsonPath("$.items[0].nextRepliesCursor").value((Object) null))
                .andExpect(jsonPath("$.items[0].root.likeCount").doesNotExist())
                .andExpect(jsonPath("$.items[0].root.seedKey").doesNotExist())
                .andExpect(jsonPath("$.nextCursor").value((Object) null));
    }

    @Test
    @DisplayName("다른 게시글의 댓글은 나오지 않는다")
    void otherPostExcluded() throws Exception {
        root(HUMAN, at(1));
        db.comment(UUID.randomUUID(), POST_2, HUMAN, null, null, "다른 글", "ACTIVE", at(2), null, null);
        assertThat(rootIds(body(""))).hasSize(1);
    }

    @Test
    @DisplayName("RT-15: 필터는 원댓글 작성자 기준 — 사람 원댓글 아래 AI 답글은 HUMAN 에, 삭제된 AI 원댓글은 AI 에 나오고 threadCounts 와 일치")
    void filterByRootAuthor() throws Exception {
        UUID h = root(HUMAN, at(1));
        reply(h, h, AI, at(2));
        UUID a = root(AI, at(3));
        UUID d = deletedRoot(AI, at(4));

        JsonNode human = body("?authorKind=HUMAN");
        assertThat(rootIds(human)).containsExactly(h.toString());
        assertThat(human.get("items").get(0).get("replies").get(0).get("author").get("kind").asText()).isEqualTo("AI");

        JsonNode ai = body("?authorKind=AI");
        assertThat(rootIds(ai)).containsExactly(a.toString(), d.toString());
        assertThat(rootIds(body(""))).containsExactly(h.toString(), a.toString(), d.toString());

        mvc.perform(get("/api/v1/posts/" + POST_1))
                .andExpect(jsonPath("$.threadCounts.all").value(3))
                .andExpect(jsonPath("$.threadCounts.human").value(1))
                .andExpect(jsonPath("$.threadCounts.ai").value(2));
    }

    @Test
    @DisplayName("삭제된 자리표시자: status DELETED, body null, 작성자 노출, canDelete=false")
    void deletedPlaceholders() throws Exception {
        UUID d = deletedRoot(AI, at(1));
        reply(d, d, HUMAN, at(2));
        threads("").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].root.status").value("DELETED"))
                .andExpect(jsonPath("$.items[0].root.body").value((Object) null))
                .andExpect(jsonPath("$.items[0].root.author.kind").value("AI"))
                .andExpect(jsonPath("$.items[0].root.canDelete").value(false))
                .andExpect(jsonPath("$.items[0].replyCount").value(1))
                // 삭제된 부모의 작성자도 노출한다(ADR 0004).
                .andExpect(jsonPath("$.items[0].replies[0].replyToAuthor.kind").value("AI"));
    }

    @Test
    @DisplayName("RT-25: 모든 limit 으로 순회해도 중복·누락이 없고 순서가 같다")
    void traversalHasNoDuplicatesOrGaps() throws Exception {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            expected.add(root(i % 2 == 0 ? HUMAN : AI, at(i + 1)).toString());
        }
        for (int limit : new int[] {1, 2, 3, 6, 7, 8}) {
            assertThat(traverse("", limit)).as("limit=%d", limit).containsExactlyElementsOf(expected);
        }
        List<String> aiOnly = expected.stream().filter(id -> expected.indexOf(id) % 2 == 1).toList();
        assertThat(traverse("&authorKind=AI", 2)).containsExactlyElementsOf(aiOnly);
    }

    @Test
    @DisplayName("nextCursor: 정확히 limit 개면 null, limit+1 개면 마지막 반환 항목 기준")
    void nextCursorBoundary() throws Exception {
        UUID r1 = root(HUMAN, at(1));
        UUID r2 = root(HUMAN, at(2));
        assertThat(body("?limit=2").get("nextCursor").isNull()).isTrue();
        root(HUMAN, at(3));
        JsonNode first = body("?limit=2");
        assertThat(first.get("nextCursor").isNull()).isFalse();
        assertThat(rootIds(first)).containsExactly(r1.toString(), r2.toString());
        JsonNode second = body("?limit=2&cursor=" + first.get("nextCursor").asText());
        assertThat(second.get("items")).hasSize(1);
        assertThat(second.get("nextCursor").isNull()).isTrue();
    }

    @Test
    @DisplayName("다음 페이지 쿼리는 행 값 비교 (created_at, id) > (?, ?) 로 나간다 — JPA 생성 SQL 확인(인덱스 사용은 미검증)")
    void nextPageUsesRowValueComparison() throws Exception {
        root(HUMAN, at(1));
        root(HUMAN, at(2));
        String cursor = body("?limit=1").get("nextCursor").asText();
        SqlRecorder.clear();
        threads("?limit=1&cursor=" + cursor).andExpect(status().isOk());
        assertThat(SqlRecorder.statements()).anyMatch(q -> q.replaceAll("\\s+", "").contains("(c1_0.created_at,c1_0.id)>(?,?)"));
    }

    @Test
    @DisplayName("RT-25: created_at 이 같으면 id 로 정렬하고(uuid 바이트 순서, 최상위 비트 1 포함) 페이지 경계에서도 중복·누락이 없다")
    void sameTimestampOrdersByUuidBytes() throws Exception {
        rootWithId(HIGH, HUMAN, at(1));
        rootWithId(LOW, HUMAN, at(1));
        List<String> expected = List.of(LOW.toString(), HIGH.toString());
        assertThat(rootIds(body(""))).containsExactlyElementsOf(expected);
        assertThat(traverse("", 1)).containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("RT-25: 같은 밀리초의 서로 다른 마이크로초 행도 중복·누락 없이 순회한다")
    void microsecondCursor() throws Exception {
        OffsetDateTime base = at(1).withNano(123_000_000);
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            expected.add(root(HUMAN, base.plusNanos(i * 1000L)).toString());
        }
        assertThat(traverse("", 1)).containsExactlyElementsOf(expected);
        assertThat(traverse("", 3)).containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("답글: 스레드당 처음 20개만, 21개째가 있으면 nextRepliesCursor 는 20번째 기준, replyCount 는 전체")
    void repliesLimitedToTwenty() throws Exception {
        UUID r = root(HUMAN, at(1));
        List<UUID> replies = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            replies.add(reply(r, r, AI, at(10 + i)));
        }
        JsonNode item = body("").get("items").get(0);
        assertThat(item.get("replies")).hasSize(20);
        assertThat(item.get("replyCount").asLong()).isEqualTo(21);
        assertThat(item.get("replies").get(19).get("id").asText()).isEqualTo(replies.get(19).toString());
        String cursor = item.get("nextRepliesCursor").asText();
        assertThat(PageCursor.decode(cursor, PageCursor.repliesScope(r)).id()).isEqualTo(replies.get(19));
    }

    @Test
    @DisplayName("답글이 정확히 20개면 nextRepliesCursor 는 null, 0개면 replyCount 0")
    void repliesBoundaryAndZero() throws Exception {
        UUID withTwenty = root(HUMAN, at(1));
        for (int i = 0; i < 20; i++) {
            reply(withTwenty, withTwenty, AI, at(10 + i));
        }
        UUID none = root(HUMAN, at(2));
        JsonNode items = body("").get("items");
        assertThat(items.get(0).get("replies")).hasSize(20);
        assertThat(items.get(0).get("nextRepliesCursor").isNull()).isTrue();
        assertThat(items.get(1).get("root").get("id").asText()).isEqualTo(none.toString());
        assertThat(items.get(1).get("replies")).isEmpty();
        assertThat(items.get(1).get("replyCount").asLong()).isZero();
    }

    @Test
    @DisplayName("답글 순서는 DB 순서(created_at, uuid 바이트)를 그대로 따른다 — 최상위 비트 1 id 포함")
    void repliesKeepDatabaseOrder() throws Exception {
        UUID r = root(HUMAN, at(1));
        db.comment(HIGH, POST_1, AI, r, r, "답글", "ACTIVE", at(5), null, null);
        db.comment(LOW, POST_1, AI, r, r, "답글", "ACTIVE", at(5), null, null);
        JsonNode replies = body("").get("items").get(0).get("replies");
        assertThat(replies.get(0).get("id").asText()).isEqualTo(LOW.toString());
        assertThat(replies.get(1).get("id").asText()).isEqualTo(HIGH.toString());
    }

    @Test
    @DisplayName("replyCount 는 삭제된 자리표시자를 포함하고, 깊은 답글의 replyToAuthor 는 직접 부모 작성자")
    void deepRepliesAndCounts() throws Exception {
        UUID r = root(HUMAN, at(1));
        UUID a1 = reply(r, r, AI, at(2));
        UUID d = deleted(r, a1, HUMAN, at(3));
        UUID a2 = reply(r, d, AI, at(4));
        JsonNode item = body("").get("items").get(0);
        assertThat(item.get("replyCount").asLong()).isEqualTo(3);
        JsonNode replies = item.get("replies");
        assertThat(replies.get(0).get("replyToAuthor").get("kind").asText()).isEqualTo("HUMAN");
        assertThat(replies.get(1).get("status").asText()).isEqualTo("DELETED");
        assertThat(replies.get(1).get("replyToAuthor").get("kind").asText()).isEqualTo("AI");
        assertThat(replies.get(2).get("id").asText()).isEqualTo(a2.toString());
        assertThat(replies.get(2).get("replyToAuthor").get("kind").asText()).isEqualTo("HUMAN");
    }

    private int queryCount(String query) throws Exception {
        SqlRecorder.clear();
        threads(query).andExpect(status().isOk());
        return SqlRecorder.statements().size();
    }

    @Test
    @DisplayName("쿼리 수는 원댓글 수와 무관하게 5개(게시글 확인, 원댓글, 답글 id, 답글 엔티티, 답글 수)이며 쓰기 문장이 없다")
    void constantQueryCount() throws Exception {
        UUID first = root(HUMAN, at(1));
        reply(first, first, AI, at(2));
        int one = queryCount("");
        for (int i = 0; i < 9; i++) {
            UUID r = root(i % 2 == 0 ? HUMAN : AI, at(10 + i));
            reply(r, r, AI, at(100 + i));
        }
        int ten = queryCount("");
        SqlRecorder.print("threads: 원댓글 10개");
        assertThat(one).isEqualTo(5);
        assertThat(ten).isEqualTo(5);
        assertThat(SqlRecorder.statements()).allMatch(q -> q.startsWith("select"));
    }

    @Test
    @DisplayName("답글이 없는 페이지는 답글 엔티티 쿼리를 생략한다(4개)")
    void noRepliesSkipsEntityQuery() throws Exception {
        root(HUMAN, at(1));
        assertThat(queryCount("")).isEqualTo(4);
    }

    @Test
    @DisplayName("부모가 처음 20개 밖에 있는 예외 데이터는 부모 작성자를 한 번만 더 읽는다")
    void parentOutsideFirstTwentyCostsOneExtraQuery() throws Exception {
        UUID r = root(HUMAN, at(1));
        // 정상 데이터에서는 일어나지 않는다: 자식이 부모보다 이른 시각(DB 제약이 막지 않음).
        UUID late = reply(r, r, AI, at(500));
        for (int i = 0; i < 20; i++) {
            reply(r, r, AI, at(10 + i));
        }
        db.comment(UUID.randomUUID(), POST_1, HUMAN, r, late, "이른 자식", "ACTIVE", at(2), null, null);
        assertThat(queryCount("")).isEqualTo(6);
    }

    @Test
    @DisplayName("입력 검증: limit 0·51·음수·비숫자, authorKind 소문자·잘못된 값 → 400 VALIDATION_ERROR, 경계 1·50 과 빈 값(기본값)은 통과")
    void validatesParameters() throws Exception {
        for (String bad : new String[] {"?limit=0", "?limit=51", "?limit=-1", "?limit=abc", "?authorKind=ai", "?authorKind=BOT"}) {
            threads(bad).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        threads("?limit=1").andExpect(status().isOk());
        threads("?limit=50").andExpect(status().isOk());
        // 빈 값은 없는 것으로 본다(Spring 이 기본값을 적용한다).
        threads("?limit=").andExpect(status().isOk());
        threads("?authorKind=").andExpect(status().isOk());
        threads("?cursor=").andExpect(status().isOk());
    }

    @Test
    @DisplayName("커서 거절 → 400 INVALID_CURSOR: 깨진 값, 다른 필터, 다른 게시글, 답글 커서")
    void rejectsCursors() throws Exception {
        root(HUMAN, at(1));
        root(HUMAN, at(2));
        String all = body("?limit=1").get("nextCursor").asText();
        threads("?cursor=" + all).andExpect(status().isOk());
        for (String bad : new String[] {"?cursor=!!!", "?authorKind=HUMAN&cursor=" + all, "?authorKind=AI&cursor=" + all}) {
            threads(bad).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
        }
        mvc.perform(get("/api/v1/posts/" + POST_2 + "/threads?cursor=" + all))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
        String replies = new PageCursor(T0.toInstant(), HIGH).encode(PageCursor.repliesScope(HIGH));
        threads("?cursor=" + replies).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
    }

    @Test
    @DisplayName("404 POST_NOT_FOUND, postId 형식 오류 400(익명은 401), 검증이 404 보다 먼저")
    void notFoundAndOrdering() throws Exception {
        UUID missing = UUID.randomUUID();
        mvc.perform(get("/api/v1/posts/" + missing + "/threads"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("POST_NOT_FOUND"));
        // 형식 오류: 익명은 공개 목록 밖이라 401(PR-1(a) 이관, 기존 400), 체인을 통과한 사용자는 기존대로 400.
        mvc.perform(get("/api/v1/posts/not-a-uuid/threads"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        mvc.perform(get("/api/v1/posts/not-a-uuid/threads").with(user("security-test-user")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        mvc.perform(get("/api/v1/posts/" + missing + "/threads?limit=0"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        mvc.perform(get("/api/v1/posts/" + missing + "/threads?cursor=!!!"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
    }
}
