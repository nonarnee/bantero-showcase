package com.bantero.thread;

import com.bantero.actor.ActorKind;
import com.bantero.auth.CurrentUserProvider;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/posts")
public class ThreadController {

    private final ThreadService service;
    private final CurrentUserProvider currentUser;

    public ThreadController(ThreadService service, CurrentUserProvider currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @GetMapping("/{postId}/threads")
    public ThreadListResponse list(
            @PathVariable UUID postId,
            @RequestParam(required = false) ActorKind authorKind,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + ThreadService.DEFAULT_LIMIT) int limit) {
        return service.list(postId, authorKind, cursor, limit, currentUser.currentActorId());
    }
}
