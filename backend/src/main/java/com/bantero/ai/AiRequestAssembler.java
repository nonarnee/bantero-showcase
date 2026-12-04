package com.bantero.ai;

import com.bantero.ai.AiReplyRequest.ContextComment;
import com.bantero.ai.AiReplyRequest.PostContext;
import com.bantero.ai.AiWorkerRepository.ContextRow;
import com.bantero.ai.AiWorkerRepository.TargetRow;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 모델 호출 요청 조립(계약 §4.2, CEO 확정 2026-11-18). DB·시계·설정 없이 입력만으로 결정되는 순수 함수다.
 *
 * <p>입력 상한은 <b>코드 포인트</b>다(토큰은 모델별 환산이 미측정이라 공급자 연동 평가에서 따로 본다): 전체 동적 입력 6,000, 트리거 1,000, 부모 1,000, 게시글 제목 200, 본문 1,500.
 * 우선순위는 트리거 → 부모 → 게시글 제목·본문 → 주변 댓글이다. 필수 항목은 필요하면 코드 포인트 경계에서 잘라 {@code truncated} 로 표시한다.
 * 주변 댓글은 최신 것부터 골라 <b>통째로</b> 넣거나 빼며(잘라 넣지 않는다) 남은 예산에 맞지 않는 첫 댓글에서 멈춘다(더 오래된 짧은 댓글로 빈틈을 메우지 않는다).
 * 댓글은 트리거·부모를 포함해 최대 10개이고 id 로 중복을 없앤다. 결과 목록은 시간순이다.
 */
final class AiRequestAssembler {

    static final int TOTAL_LIMIT = 6_000;
    static final int TRIGGER_LIMIT = 1_000;
    static final int PARENT_LIMIT = 1_000;
    static final int TITLE_LIMIT = 200;
    static final int POST_BODY_LIMIT = 1_500;
    static final int MAX_COMMENTS = 10;

    private AiRequestAssembler() {}

    private record Cut(String text, boolean truncated) {
        int length() {
            return text.codePointCount(0, text.length());
        }
    }

    /** 코드 포인트 경계에서 자른다(서로게이트 쌍을 가르지 않는다). */
    private static Cut cut(String text, int limit) {
        if (text.codePointCount(0, text.length()) <= limit) {
            return new Cut(text, false);
        }
        return new Cut(text.substring(0, text.offsetByCodePoints(0, limit)), true);
    }

    /**
     * @param target 트리거·부모·게시글(호출 가능 상태: 트리거 ACTIVE, 부모 ACTIVE, 게시글 있음)
     * @param recent 같은 스레드의 최근 ACTIVE 댓글, 오래된 것부터(트리거가 들어 있을 수도, 부모가 창 밖일 수도 있다)
     */
    static AiReplyRequest assemble(UUID jobId, int attempt, UUID triggerId, TargetRow target, List<ContextRow> recent) {
        UUID parentId = target.parentId();
        Cut trigger = cut(target.triggerBody(), TRIGGER_LIMIT);
        Cut parent = cut(target.parentBody(), PARENT_LIMIT);
        Cut title = cut(target.postTitle(), TITLE_LIMIT);
        Cut postBody = cut(target.postBody(), POST_BODY_LIMIT);

        int remaining = TOTAL_LIMIT - trigger.length() - parent.length() - title.length() - postBody.length();
        int slots = MAX_COMMENTS - 2; // 트리거와 부모는 항상 포함(자기 자신을 부모로 가리킬 수 없다: ck_comments_reply_not_self)

        // 주변 댓글: 최신 → 오래된 순으로 통째 선택, 첫 불일치에서 멈춘다. 트리거·부모는 위에서 이미 확보했으므로 제외한다.
        List<UUID> pickedIds = new ArrayList<>();
        for (int i = recent.size() - 1; i >= 0; i--) {
            ContextRow row = recent.get(i);
            if (row.id().equals(triggerId) || row.id().equals(parentId)) {
                continue;
            }
            int length = row.body().codePointCount(0, row.body().length());
            if (pickedIds.size() >= slots || length > remaining) {
                break;
            }
            pickedIds.add(row.id());
            remaining -= length;
        }

        // 시간순으로 되돌린다. 부모가 창 밖이면 모든 창 댓글보다 오래됐으므로 맨 앞, 트리거가 창에 없으면 가장 최신이므로 맨 뒤다.
        List<ContextComment> context = new ArrayList<>();
        boolean parentSeen = false;
        boolean triggerSeen = false;
        for (ContextRow row : recent) {
            if (row.id().equals(triggerId)) {
                context.add(new ContextComment(triggerId, target.triggerAuthorKind(), trigger.text(), trigger.truncated()));
                triggerSeen = true;
            } else if (row.id().equals(parentId)) {
                context.add(new ContextComment(parentId, target.parentAuthorKind(), parent.text(), parent.truncated()));
                parentSeen = true;
            } else if (pickedIds.contains(row.id())) {
                context.add(new ContextComment(row.id(), row.authorKind(), row.body(), false));
            }
        }
        if (!parentSeen) {
            context.add(0, new ContextComment(parentId, target.parentAuthorKind(), parent.text(), parent.truncated()));
        }
        if (!triggerSeen) {
            context.add(new ContextComment(triggerId, target.triggerAuthorKind(), trigger.text(), trigger.truncated()));
        }
        return new AiReplyRequest(jobId, attempt, triggerId, parentId,
                new PostContext(title.text(), postBody.text(), title.truncated(), postBody.truncated()), List.copyOf(context));
    }
}
