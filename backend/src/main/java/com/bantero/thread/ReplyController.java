package com.bantero.thread;

import com.bantero.auth.CurrentUserProvider;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/comments")
public class ReplyController {

    private final ReplyService service;
    private final CurrentUserProvider currentUser;

    public ReplyController(ReplyService service, CurrentUserProvider currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @GetMapping("/{rootCommentId}/replies")
    public ReplyListResponse list(
            @PathVariable UUID rootCommentId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + ThreadService.DEFAULT_LIMIT) int limit) {
        return service.list(rootCommentId, cursor, limit, currentUser.currentActorId());
    }
}
