package com.bantero.ai;

import java.time.LocalDate;

/**
 * claim 이 PICK 행(행 락을 쥔 채)에서 읽은 세대 값. 실패 기록 트랜잭션(F4 2단계)이 "그 세대의 실패"만 기록하도록 비교하는 기준이다.
 * claim 트랜잭션이 롤백돼도 이 값은 메모리에 남는다. status 는 QUEUED 또는 RUNNING 이다.
 */
public record ClaimSeen(String status, int attemptCount, int claimFailureCount, LocalDate reservedBudgetDate) {}
