package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.ai.AiReplyRequest.ContextComment;
import com.bantero.ai.AiWorkerRepository.ContextRow;
import com.bantero.ai.AiWorkerRepository.TargetRow;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 요청 조립(순수 함수, DB·Spring 없음)의 상한·우선순위·중복·시간순·코드 포인트 절단 시험(계약 §4.2).
 * 상한은 코드 포인트이며 전체 동적 입력 6,000, 트리거 1,000, 부모 1,000, 제목 200, 게시글 본문 1,500, 댓글 최대 10개(트리거·부모 포함)다.
 */
class AiRequestAssemblerTest {

    private static final UUID JOB = UUID.randomUUID();
    private static final UUID TRIGGER = UUID.randomUUID();
    private static final UUID PARENT = UUID.randomUUID();

    private static TargetRow target(String triggerBody, String parentBody, String title, String postBody) {
        return new TargetRow("ACTIVE", "HUMAN", triggerBody, PARENT, "ACTIVE", "AI", parentBody, title, postBody);
    }

    private static ContextRow row(UUID id, int codePoints) {
        return new ContextRow(id, "HUMAN", "가".repeat(codePoints));
    }

    /** 오래된 것부터 n 개(길이 각각 len). */
    private static List<ContextRow> others(int n, int len) {
        List<ContextRow> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(row(UUID.randomUUID(), len));
        }
        return rows;
    }

    private static int cp(String s) {
        return s.codePointCount(0, s.length());
    }

    private static int dynamicInput(AiReplyRequest r) {
        return cp(r.post().title()) + cp(r.post().body()) + r.context().stream().mapToInt(c -> cp(c.body())).sum();
    }

    private static AiReplyRequest assemble(TargetRow t, List<ContextRow> recent) {
        return AiRequestAssembler.assemble(JOB, 1, TRIGGER, t, recent);
    }

    @Test
    @DisplayName("부모가 최근 창 안에 있으면 한 번만, 시간순으로 들어가고 트리거가 맨 뒤다(중복 없음)")
    void parentInsideWindow() {
        List<ContextRow> recent = new ArrayList<>(others(3, 10));
        recent.add(new ContextRow(PARENT, "AI", "부모"));
        recent.addAll(others(2, 10));
        recent.add(new ContextRow(TRIGGER, "HUMAN", "트리거"));
        AiReplyRequest r = assemble(target("트리거", "부모", "제목", "본문"), recent);

        assertThat(r.includedCommentIds()).doesNotHaveDuplicates().hasSize(7);
        assertThat(r.includedCommentIds()).containsExactlyElementsOf(recent.stream().map(ContextRow::id).toList());
        assertThat(r.context().get(r.context().size() - 1).id()).isEqualTo(TRIGGER);
        assertThat(r.parentCommentId()).isEqualTo(PARENT);
    }

    @Test
    @DisplayName("부모가 창 밖이면 맨 앞에 붙고, 트리거가 창에 없으면 맨 뒤에 붙는다(부재를 삭제로 해석하지 않는다)")
    void parentOutsideAndTriggerMissingFromWindow() {
        List<ContextRow> recent = others(4, 10);
        AiReplyRequest r = assemble(target("트리거", "부모", "제목", "본문"), recent);

        assertThat(r.context().get(0).id()).isEqualTo(PARENT);
        assertThat(r.context().get(r.context().size() - 1).id()).isEqualTo(TRIGGER);
        assertThat(r.includedCommentIds()).hasSize(6).doesNotHaveDuplicates();
        assertThat(r.includedCommentIds().subList(1, 5)).containsExactlyElementsOf(recent.stream().map(ContextRow::id).toList());
    }

    @Test
    @DisplayName("댓글은 트리거·부모를 포함해 최대 10개이고 최신 것부터 고른다")
    void atMostTenComments() {
        List<ContextRow> recent = new ArrayList<>(others(15, 5));
        recent.add(new ContextRow(TRIGGER, "HUMAN", "트리거"));
        AiReplyRequest r = assemble(target("트리거", "부모", "제목", "본문"), recent);

        assertThat(r.context()).hasSize(10);
        List<UUID> newestEight = recent.subList(7, 15).stream().map(ContextRow::id).toList();
        assertThat(r.includedCommentIds()).containsAll(newestEight).contains(TRIGGER, PARENT);
    }

    @Test
    @DisplayName("전체 예산: 통째로 들어가는 최신 댓글만 고르고 맞지 않는 첫 댓글에서 멈춘다(더 오래된 짧은 댓글로 메우지 않는다)")
    void budgetStopsAtFirstMiss() {
        // 필수 항목 길이 10+10+5+5 = 30 → 남은 5,970
        List<ContextRow> recent = new ArrayList<>();
        ContextRow oldShort = row(UUID.randomUUID(), 10);
        ContextRow tooBig = row(UUID.randomUUID(), 1_000);
        List<ContextRow> fitting = others(5, 1_000); // 5 × 1,000 = 5,000 → 남은 970
        recent.add(oldShort);
        recent.add(tooBig);
        recent.addAll(fitting);
        AiReplyRequest r = assemble(target("가".repeat(10), "나".repeat(10), "제목입니다", "본문입니다"), recent);

        assertThat(r.includedCommentIds()).contains(fitting.stream().map(ContextRow::id).toArray(UUID[]::new));
        assertThat(r.includedCommentIds()).as("1,000 이 남은 970 에 맞지 않아 멈춘다: 그보다 오래된 댓글은 짧아도 넣지 않는다")
                .doesNotContain(tooBig.id(), oldShort.id());
        assertThat(dynamicInput(r)).isLessThanOrEqualTo(AiRequestAssembler.TOTAL_LIMIT);
    }

    @Test
    @DisplayName("필수 항목 상한: 트리거 1,000 · 부모 1,000 · 제목 200 · 본문 1,500 에서 잘리고 절단 사실이 표시된다. 경계값(정확히 상한)은 자르지 않는다")
    void requiredItemLimits() {
        AiReplyRequest over = assemble(target("가".repeat(1_001), "나".repeat(1_001), "제".repeat(201), "본".repeat(1_501)), List.of());
        ContextComment parent = over.context().get(0);
        ContextComment trigger = over.context().get(1);
        assertThat(cp(trigger.body())).isEqualTo(1_000);
        assertThat(trigger.truncated()).isTrue();
        assertThat(cp(parent.body())).isEqualTo(1_000);
        assertThat(parent.truncated()).isTrue();
        assertThat(cp(over.post().title())).isEqualTo(200);
        assertThat(over.post().titleTruncated()).isTrue();
        assertThat(cp(over.post().body())).isEqualTo(1_500);
        assertThat(over.post().bodyTruncated()).isTrue();

        AiReplyRequest exact = assemble(target("가".repeat(1_000), "나".repeat(1_000), "제".repeat(200), "본".repeat(1_500)), List.of());
        assertThat(exact.context()).allSatisfy(c -> assertThat(c.truncated()).isFalse());
        assertThat(exact.post().titleTruncated()).isFalse();
        assertThat(exact.post().bodyTruncated()).isFalse();
    }

    @Test
    @DisplayName("필수 항목이 모두 상한이어도(3,700) 주변 댓글에 2,300 이 남아 통째로 들어가는 2개가 포함되고 전체는 6,000 이하다")
    void requiredItemsNeverStarveContext() {
        List<ContextRow> recent = others(8, 1_000);
        AiReplyRequest r = assemble(target("가".repeat(1_000), "나".repeat(1_000), "제".repeat(200), "본".repeat(1_500)), recent);

        assertThat(r.context()).hasSize(4); // 트리거 + 부모 + 주변 2개(2,000 ≤ 2,300 < 3,000)
        assertThat(dynamicInput(r)).isEqualTo(5_700).isLessThanOrEqualTo(AiRequestAssembler.TOTAL_LIMIT);
    }

    @Test
    @DisplayName("유니코드: 보조 평면 문자(이모지)는 코드 포인트 경계에서 잘리고 서로게이트 쌍이 깨지지 않는다")
    void cutsOnCodePointBoundary() {
        String postBody = "a".repeat(1_499) + "😀😀😀"; // 코드 포인트 1,502, UTF-16 1,505
        AiReplyRequest r = assemble(target("트리거", "부모", "제목", postBody), List.of());

        assertThat(cp(r.post().body())).isEqualTo(1_500);
        assertThat(r.post().body()).endsWith("😀");
        assertThat(r.post().bodyTruncated()).isTrue();
        assertThat(r.post().body().codePoints()).noneMatch(c -> c >= 0xD800 && c <= 0xDFFF);

        String emojiTrigger = "😀".repeat(1_001);
        ContextComment t = assemble(target(emojiTrigger, "부모", "제목", "본문"), List.of()).context().get(1);
        assertThat(cp(t.body())).isEqualTo(1_000);
        assertThat(t.body().codePoints()).noneMatch(c -> c >= 0xD800 && c <= 0xDFFF);
    }

    @Test
    @DisplayName("toString 에는 본문이 없다(요청·댓글·게시글)")
    void toStringHidesBodies() {
        AiReplyRequest r = assemble(target("비밀트리거본문", "비밀부모본문", "비밀제목", "비밀게시글본문"), List.of());
        assertThat(r.toString() + r.context() + r.post()).doesNotContain("비밀");
    }
}
