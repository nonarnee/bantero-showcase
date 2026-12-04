package com.bantero.ai;

import com.bantero.auth.CurrentUserProvider;
import com.bantero.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 작업 조회 API(읽기 전용, 계약 §5). 경로 변수가 UUID 가 아니면 기존 핸들러가 400 VALIDATION_ERROR 로 처리한다. */
@RestController
@RequestMapping("/api/v1")
public class AiJobController {

    private final AiJobService service;
    private final CurrentUserProvider currentUser;

    public AiJobController(AiJobService service, CurrentUserProvider currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @GetMapping("/ai-reply-jobs/{jobId}")
    public AiJobView get(@PathVariable UUID jobId) {
        return service.get(jobId, currentUser.currentActorId());
    }

    /**
     * 진행 중 작업만(QUEUED·RUNNING). {@code activeOnly} 는 생략하거나 정확히 한 번 {@code true} 일 때만 허용한다: false·빈 값·잘못된 값·중복은 400.
     * 전체 작업 이력 조회는 제공하지 않는다.
     */
    @GetMapping("/posts/{postId}/ai-reply-jobs")
    public AiJobView.ListResponse listActive(@PathVariable UUID postId, HttpServletRequest request) {
        String[] values = request.getParameterValues("activeOnly");
        if (values != null && (values.length != 1 || !"true".equals(values[0]))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "activeOnly 는 생략하거나 true 여야 해요.");
        }
        return service.listActive(postId, currentUser.currentActorId());
    }
}
