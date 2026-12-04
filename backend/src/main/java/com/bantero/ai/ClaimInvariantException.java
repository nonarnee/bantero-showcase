package com.bantero.ai;

/** claim 안의 불변식 위반(행 락을 쥔 UPDATE·예산 (b)(c) 가 1행이 아님, FK 로 불가능한 트리거 부재). 롤백 대상이며 임의로 보정하지 않는다. 메시지에는 값을 넣지 않는다. */
final class ClaimInvariantException extends IllegalStateException {
    ClaimInvariantException(String message) {
        super(message);
    }
}
