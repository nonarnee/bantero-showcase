package com.bantero.ai;

import java.util.UUID;

/**
 * claim 이 던진 예외를 단계({@link ClaimPhase})와 PICK 행에서 얻은 jobId 와 함께 감싼 것. 원 예외는 cause 로 보존한다.
 * 이 예외의 메시지는 고정 문구이며 원 예외의 메시지를 옮기지 않는다(로그 금지 정책).
 */
public final class ClaimFailure extends RuntimeException {

    private final ClaimPhase phase;
    private final UUID pickedJobId;
    private final ClaimSeen seen;

    public ClaimFailure(ClaimPhase phase, UUID pickedJobId, Throwable cause) {
        this(phase, pickedJobId, null, cause);
    }

    public ClaimFailure(ClaimPhase phase, UUID pickedJobId, ClaimSeen seen, Throwable cause) {
        super("claim failed", cause);
        this.phase = phase;
        this.pickedJobId = pickedJobId;
        this.seen = seen;
    }

    /** PICK 행(또는 MAP 실패 시 세대 네 컬럼)에서 읽은 세대 값. 알 수 없으면 null. */
    public ClaimSeen seen() {
        return seen;
    }

    public ClaimPhase phase() {
        return phase;
    }

    /** PICK 결과 행에서만 얻은 jobId. 행을 얻기 전에 난 예외면 null. */
    public UUID pickedJobId() {
        return pickedJobId;
    }
}
