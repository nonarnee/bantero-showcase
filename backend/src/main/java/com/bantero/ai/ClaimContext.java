package com.bantero.ai;

import java.util.UUID;

/** {@link AiJobClaimer#claim()} 호출마다 새로 만드는 지역 객체. 필드를 공유하지 않으므로 스레드 안전 문제가 없다. 메모리 연산뿐이라 SQL·락 순서에 영향이 없다. */
final class ClaimContext {
    ClaimPhase phase = ClaimPhase.PICK;
    UUID pickedJobId;
    /** PICK 행에서 읽은 세대 값(없으면 null). 실패 기록 트랜잭션의 비교 기준이다. */
    ClaimSeen seen;
}
