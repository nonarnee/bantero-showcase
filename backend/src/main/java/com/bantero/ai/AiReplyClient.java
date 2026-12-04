package com.bantero.ai;

/**
 * 모델 호출 경계. 호출은 트랜잭션 밖의 별도 호출 스레드에서 실행되며 DB 에 접근해서는 안 된다(계약 §4.1).
 * 실제 호출을 중단하려면 구현이 인터럽트에 반응하거나 자체 timeout 을 가져야 한다. 논리적 timeout 은 중단을 보장하지 않는다.
 */
public interface AiReplyClient {

    AiReplyResult generate(AiReplyRequest request) throws InterruptedException;
}
