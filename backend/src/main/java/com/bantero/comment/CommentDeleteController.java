package com.bantero.comment;

import com.bantero.auth.CurrentUserProvider;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** DELETE /api/v1/comments/{commentId} (계약 §3.4). 본문과 Idempotency-Key 는 쓰지 않는다. 삭제는 본질적으로 멱등이다. */
@RestController
@RequestMapping("/api/v1/comments")
public class CommentDeleteController {

    private final CommentDeleteService service;
    private final CurrentUserProvider currentUser;

    public CommentDeleteController(CommentDeleteService service, CurrentUserProvider currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @DeleteMapping("/{commentId}")
    public ResponseEntity<Void> delete(@PathVariable UUID commentId) {
        service.delete(currentUser.requireActorId(), commentId);
        return ResponseEntity.noContent().build();
    }
}
