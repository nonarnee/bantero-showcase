# 3단계 PostgreSQL 인터리빙 실험 기록: E1(예산 upsert)·E2(fencing)

- 작성: 2026-10-31. CEO 승인 실험(2026-10-30). **운영 코드·계약·V1·API 를 바꾸지 않는 독립 테스트**이며, 후보 스키마는 테스트 리소스(`backend/src/test/resources/db/stage3-candidate/V2__stage3_candidate.sql`)다.
- 코드: 브랜치 `test/api-stage3-e1-e2-experiments`(커밋 `9880641`, 아직 push·PR 전), `E1BudgetUpsertInterleavingTest`·`E2FencingInterleavingTest`·`support/RawSession`·`support/Observations`.
- 환경: 로컬 macOS(Colima), Testcontainers PostgreSQL **17.11**, 기본 격리 수준 READ COMMITTED. **CI(Linux)에서는 실행하지 않았다.** 로컬 전체 `./gradlew clean build` 379개 통과(실패·오류·건너뜀 0).
- 방법: 두 세션을 별도 연결·수동 트랜잭션(autocommit 끔)으로 통제한다. 선행자가 문장을 실행하고 커밋하지 않은 채, 후발자 문장을 다른 스레드에서 보낸다. 후발자가 락에서 기다리는 것을 `pg_stat_activity`(`wait_event_type='Lock'`)로 확인한 뒤 선행자를 커밋(또는 롤백)한다. sleep 으로 순서를 가정하지 않았다.
- 기록 방식: 실행된 SQL·영향 행 수·SQLState·최종 상태를 `Observations` 가 시험 출력에 남긴다(아래 표는 그 출력).
- 변이 확인: (a)의 ON CONFLICT WHERE 를 `where true` 로 바꾸면 E1-1·E1-2 가 실패하고, fenced 완료·Transient 의 `attempt_count` 조건을 빼면 E2-1·E2-5, E2-3 이 각각 실패했다(모두 원복).

## E1. 예산 조건부 upsert 의 후발자 재평가
검증하려는 가정: 계약 `stage3-api-db.md` §3.1.3 의 (a) 예약, (d) 재시도·복구 소비에서, 대기하던 후발자가 선행자 커밋 뒤 `ON CONFLICT … DO UPDATE … WHERE` 를 최신 행 버전으로 다시 평가한다. 평가하지 않으면 한도를 넘는 UPDATE 가 나가 `ck_ai_daily_budgets_limit` CHECK(23514)에 걸릴 것이다.
| ID | 시나리오 | 선행자 A | 후발자 B | B 영향 행 | SQLState | 최종 상태 | 결과 |
|---|---|---|---|---|---|---|---|
| E1-1 | 행 r=29,c=0,limit=30. (a) 대 (a) | (a) 1행, 커밋 | (a) 대기 후 | **0** | 없음 | r=30,c=0 | 한도 도달로 거절. WHERE 재평가됨 |
| E1-2 | 행 없음, limit=1. 첫 행 생성 경쟁 (a) 대 (a) | (a) INSERT 1행, 커밋 | (a) 유니크 충돌 대기 후 | **0** | 없음 | r=1,c=0,limit=1 | 충돌 분기의 WHERE 가 평가되어 거절 |
| E1-3 | 행 없음, limit=30. 첫 행 생성 경쟁 | (a) INSERT 1행, 커밋 | (a) 대기 후 | 1 | 없음 | r=2 | 둘 다 성공 |
| E1-4 | 행 없음, limit=30. 선행자 롤백 | (a) INSERT 1행, **롤백** | (a) 대기 후 | 1 | 없음 | r=1 | 후발자가 새 행을 INSERT |
| E1-5 | 행 r=29,c=0,limit=30. (d) 대 (d) | (d) 1행, 커밋 | (d) 대기 후 | **0** | 없음 | r=29,c=1 | 합 30 에서 거절 |
| E1-6 | 행 r=29,c=0,limit=30. (a) 선행, (d) 후발 | (a) 1행, 커밋 | (d) 대기 후 | **0** | 없음 | r=30,c=0 | 서로 다른 문장 사이에서도 거절 |
확인된 것(이 PostgreSQL 17.11, 이 문장 형태, 단일 행·2세션 한정): 대기하던 후발자는 선행자 커밋 뒤 ON CONFLICT 의 WHERE 를 갱신된 행으로 다시 평가했고, 한도 경계에서 한도 초과 UPDATE 와 CHECK 위반(23514)은 한 번도 나오지 않았다. 선행자가 롤백하면 후발자가 새 행을 만들었다.
해석 제한(CEO 지시 2026-10-31): 이 결과는 PostgreSQL 17.11·READ COMMITTED·단일 행·2세션·위 SQL 형태에 한정한다. 이 결과만으로 `limit_calls` 스냅샷을 필수로 확정하지 않으며 정책 선택 사항으로 둔다.
확인하지 않은 것: 3개 이상 동시 세션(RT-40 의 40건 동시 등록), 다른 PostgreSQL 버전·격리 수준, 다중 날짜 행, T안(등록 시 읽기만)의 40건 오버슈트(E4), 락 사이클(E5).

## E2. 재점유 뒤 낡은 워커의 fencing
검증하려는 가정: W1(attempt 1)이 lease 만료 뒤 W2(attempt 2)에 재점유된 상태에서, W2 의 claim 트랜잭션이 커밋되기 전에 W1 이 보낸 UPDATE 가 대기했다가 커밋 뒤 WHERE 를 다시 평가해 0행이 된다. 또한 현재 계약 §4(완료만 fencing)에서 N1(Transient 미fencing + claim 재시도 경로의 attempt_count 상한 누락)이 실제로 시도 한도를 넘기는지 재현한다. MAX=2.
| ID | 낡은 워커 W1 의 문장 | 재점유 W2 | W1 영향 행 | SQLState | 최종 상태 | 결과 |
|---|---|---|---|---|---|---|
| E2-1 | fenced 완료 `status='RUNNING' and attempt_count=1` | 복구 claim 1→2, 커밋 | **0** | 없음 | RUNNING, attempt 2, lease 있음 | fencing 성립 |
| E2-2 | 미fenced Transient `status='RUNNING'` 만 확인 | 같음 | **1** | 없음 | QUEUED, attempt 2 → 이어서 상한 없는 재시도 claim 으로 **RUNNING, attempt 3** | **N1 재현**: 시도 한도 MAX=2 초과 |
| E2-3 | fenced Transient `… and attempt_count=1` | 같음 | **0** | 없음 | RUNNING, attempt 2 | 낡은 Transient 가 W2 의 점유를 덮지 못함 |
| E2-4 | 미fenced Transient 로 QUEUED(attempt 2) 만든 뒤, `attempt_count < 2` 검사가 있는 재시도 claim | 같음 | claim **0** | 없음 | QUEUED, attempt 2 그대로 | N1 정정(상한 검사)만으로는 작업이 **영원히 QUEUED 로 남는다**(정리 규칙 필요). fencing 이 이 상태에 도달하지 못하게 막는 것이 근본 |
| E2-5 | (대조) 재점유 커밋 **뒤에** 시작한 fenced 완료 | 복구 claim 1→2, 커밋 | **0** | 없음 | RUNNING, attempt 2 | 대기 없이도 0행 |
확인된 것(이 PostgreSQL 17.11, 단일 작업 행, READ COMMITTED, 2세션 한정): `(status='RUNNING' and attempt_count=:n)` 조건의 UPDATE 는 재점유 트랜잭션 커밋 뒤 0행이 되었고, 같은 상황에서 `status` 만 확인하는 UPDATE 는 1행 갱신해 W2 의 점유를 덮었다. 현재 계약 형태의 SQL 로 시도 횟수가 MAX 를 넘는 것을 재현했다.
확인하지 않은 것: 실제 워커·claim·complete 서비스 코드(아직 없음), SKIP LOCKED 와의 상호작용(E6), 낡은 Reply 완료가 AI 댓글 INSERT 에 도달하지 않는 서비스 수준 동작(RT-47), lease 를 조건에 넣는 안, 다중 인스턴스·프로세스 정지에서 낡은 워커가 실제로 생기는 빈도.
