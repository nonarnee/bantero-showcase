package com.bantero.comment;

import com.bantero.web.ApiException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 댓글 삭제(계약 §3.4, ADR 0004). 단문 UPDATE 하나로 삭제하고, 영향 행이 0일 때만 락 없는 조회로 원인을 가른다.
 * 판정은 <b>소유권 먼저, 상태 나중</b>이다(삭제된 타인 댓글과 AI 댓글도 403).
 * <ol>
 *   <li>행 없음 → 404 {@code COMMENT_NOT_FOUND}</li>
 *   <li>작성자가 내가 아니거나 AI → 403 {@code FORBIDDEN}</li>
 *   <li>내 것이고 이미 DELETED → 204(멱등, 동시 삭제에서 진 쪽 포함, {@code deleted_at} 은 덮어쓰지 않는다)</li>
 *   <li>내 것이고 ACTIVE → UPDATE 시점에는 보이지 않다가 두 문장 사이에 커밋된 행. 한 번 더 시도하고 그래도 0이면 내부 오류</li>
 * </ol>
 * 락 순서: 삭제는 {@code comments} 한 행의 단문이라 다른 락을 쥔 채 기다리지 않는다(등록의 키 행 → 부모 FOR SHARE 와 사이클을 만들지 않는다).
 * 전제: 행이 ACTIVE → DELETED 로만 가고 {@code author_id} 가 바뀌지 않는다(3단계에서 댓글을 UPDATE 하는 경로가 생기면 다시 분석한다).
 */
@Service
public class CommentDeleteService {

    private static final Logger log = LoggerFactory.getLogger(CommentDeleteService.class);

    private final CommentRepository comments;

    public CommentDeleteService(CommentRepository comments) {
        this.comments = comments;
    }

    @Transactional
    public void delete(UUID actorId, UUID commentId) {
        if (comments.softDelete(commentId, actorId) == 1) {
            return;
        }
        var row = comments.findOwnership(commentId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND", "댓글을 찾을 수 없어요."));
        if (!actorId.equals(row.getAuthorId()) || !"HUMAN".equals(row.getAuthorKind())) {
            // 대상 댓글·사용자 ID 는 로그에 남기지 않는다.
            log.warn("본인이 아니거나 AI 가 쓴 댓글의 삭제 요청을 거절했어요.");
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "삭제할 수 없는 댓글이에요.");
        }
        if ("DELETED".equals(row.getStatus())) {
            return;
        }
        if (comments.softDelete(commentId, actorId) != 1) {
            throw new IllegalStateException("삭제 UPDATE 가 두 번 모두 0행이에요.");
        }
    }
}
