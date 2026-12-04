# 3단계 정산 R·복구 P1 정책 결정과 F1~F7 처리, 동시성 실험 X1~X7 기록

- 작성: 2026-10-31. CEO 결정(2026-10-31)을 정리한다. 문서 전용이며 운영 코드·운영 마이그레이션은 바꾸지 않았다.
- **승인된 정책과 PostgreSQL 미검증 가정을 구분한다.** 승인은 정책에 대한 것이고, R 의 PostgreSQL 동시성 안전성은 최종 검증되지 않았다(아래 §4 의 실험은 관찰 범위가 한정돼 있다).
- ADR 0008 은 정산 R·P1 을 정책으로 승인했지만 **전체 최종 승인은 보류**다. 워커·예산 정산·lease 복구의 구현은 시작하지 않았다.

## 1. 승인된 정책 (CEO 2026-10-31)
| 영역 | 결정 |
|---|---|
| 정산 | **R 채택.** D3 의 예약·소비·해제 회계와 I3·I5 불변식을 유지한다. 재시도·복구 claim 은 `(d)`, 최초 claim 은 `(b)`, 등록은 `(a)` |
| 복구·취소 | **P1 채택.** 트리거가 삭제된 작업은 복구 및 B1 정리 단계에서 **CANCELLED 를 우선**한다. 트리거는 락 없이 읽는다. P1 은 **최선 노력**이며, 이미 소비된 모델 호출을 소급 취소하지 않는다(X5 의 B 결과) |
| 기존 | O4(fencing + O1), B1 방향, 내부·공개 코드 분리(A안)는 유지 |
| 예산 | 3단계에서는 재시도 전용 예산을 별도로 예약하지 않는다. **F1(재시도가 당일 한도에 막힐 수 있음)을 허용**한다. 날짜가 바뀐 뒤 claim 에서 새 날짜 한도가 부족하면 **`FAILED(BUDGET_LIMIT)`로 종료**한다. 다음 날로 자동 이월하거나 QUEUED 로 대기시키지 않는다. **`QUEUED` 는 생성 성공을 보장하지 않는 상태**다(아래 §1.1) |
| `limit_calls` | 스냅샷은 2026-10-31 CEO 가 **채택**했다(계약 §0.2 #3). 이 문서의 이전 서술은 결정 전 기록이다 |
| 오류 | 미매핑 내부 `failure_code` 는 외부 API 에서 기본적으로 `GENERATION_FAILED`. 내부 상세 코드는 API 에 노출하지 않고 로그에 기록 |
| UI | `FAILED(BUDGET_LIMIT)`: "오늘의 AI 응답 한도에 도달해 답글을 생성하지 못했어요." 일반 생성 실패: "AI 답글을 불러오지 못했어요." `CANCELLED`: 실패 안내를 표시하지 않는다. 프런트 연동 시 공개 응답 계약과 문구가 일치하는지 확인한다 |
| 실험 | X1, X2, X4, X5, X6, X7 승인(실행함, §4). **X3(S 의 소비 이전 크래시 정산)은 보류** |
| 문서 | F2 정정, F3 의 R 전제 명시, F4 는 CTO 제안, F7 은 알려진 한계와 실험 |

### 1.1 `QUEUED` 는 생성 성공을 보장하지 않는다 (계약에 명시)
등록 응답이 `aiReply.status="QUEUED"` 인 것은 "작업이 접수되고 예약 슬롯 1개를 쥐었다"는 뜻일 뿐이다. 아래 경로에서 AI 답글이 만들어지지 않을 수 있다: 호출 전 트리거 삭제(CANCELLED), 자정 뒤 새 날짜 한도 부족(`FAILED(BUDGET_LIMIT)`), 재시도 시 당일 한도 도달(F1), 시도 한도 도달(`FAILED(TRANSIENT_ERROR)`/`LEASE_EXPIRED`), Skip, 출력 검증 실패, 예외. 클라이언트는 `QUEUED` 를 약속으로 표시하지 않고, 최종 상태(SUCCEEDED/FAILED/CANCELLED/SKIPPED)로 UI 를 확정한다.

## 2. 공개 오류·UI 매핑 (승인 반영)
| 내부 코드 | 공개 `failureCode`·재생 `aiReply.reason`(FAILED 일 때) | 화면 문구 |
|---|---|---|
| `TRANSIENT_ERROR`, `PERMANENT_ERROR`, `ATTEMPTS_EXHAUSTED`, `LEASE_EXPIRED` | `GENERATION_FAILED` | "AI 답글을 불러오지 못했어요." |
| `BUDGET_LIMIT` | `BUDGET_LIMIT` | "오늘의 AI 응답 한도에 도달해 답글을 생성하지 못했어요." |
| `INVALID_OUTPUT`, `UNEXPECTED`, `BUDGET_INCONSISTENT`, 그 밖의 미매핑 코드 | `GENERATION_FAILED` (미매핑 기본 규칙, 승인) | "AI 답글을 불러오지 못했어요." |
| (`CANCELLED`, 재생에서 FAILED 가 아님) | `reason` = `null` | 실패 안내를 표시하지 않음 |
- 이 문구는 IMPLEMENTATION §5.5 에 반영했다. 기존 NOT_SCHEDULED 안내('지금은 AI 답글을 제공하지 않아요.')는 **등록 시점에 작업이 만들어지지 않은 경우**에 그대로 쓰고, 위 `FAILED(BUDGET_LIMIT)` 문구는 **접수 뒤 한도 때문에 실패한 경우**에 쓴다(두 경우를 구분).
- 현재 프런트에 `failureCode` 소비자는 없다. 연동 시 공개 코드와 문구가 일치하는지 확인하는 시험을 둔다(RT-69 확장).

## 3. F1~F7 처리
| ID | 분류 | 처리 |
|---|---|---|
| F1 | 설계 귀결 | **허용(승인).** R 에서 하루 예약이 한도에 닿으면 모든 Transient 재시도가 `FAILED(BUDGET_LIMIT)` 로 끝난다. 재시도 몫을 따로 두지 않는다. §1.1 에 명시 |
| F2 | 문서 모순 | **정정함.** 비교 문서 §9.3 의 "한도 가득 → FAILED(BUDGET_LIMIT)" 행을 정정했다: 트리거를 `(d)` 앞에서 읽으므로 트리거가 삭제된 작업은 한도 여유/가득과 날짜 경과에 관계없이 시도 한도 미도달이면 CANCELLED, 시도 한도 도달이면 P1 CANCELLED / P2 FAILED(LEASE_EXPIRED) 이고 BUDGET_LIMIT 은 나오지 않는다 |
| F3 | 확인된 불일치(코드 대조) | **명시함.** 후보 스키마의 예약-상태 CHECK(`(status='QUEUED' and attempt_count=0) = (reserved_budget_date is not null)`)는 **R 의 전제**다. S 는 교체, T 는 제거가 필요했다. R 채택으로 후보와 일치하지만, 후보 V2 는 테스트 리소스이고 운영 마이그레이션은 아직 없다 |
| F4 | 잠재 위험 | **CTO 가 운영·복구 정책을 제안함**(§5, 미승인). 반복 claim 예외로 인한 무한 실패와 앞줄 막힘 방지 |
| F5 | 계약 공백 | **해소(승인).** §2 의 문구 |
| F6 | 잠재 위험(S 전용) | S 를 채택하지 않았으므로 해당 없음 |
| F7 | 알려진 한계 | **기록함.** 자정 뒤 claim 에서 새 날짜 한도를 신규 등록이 먼저 차지하면 이미 수락한(201 QUEUED) 작업이 `FAILED(BUDGET_LIMIT)` 로 끝난다. X7 이 SQL 수준에서 재현했다(§4). 정책으로 받아들인다(§1) |

## 4. 동시성 실험 기록 (로컬, PostgreSQL 17.11 Testcontainers, PR #37 로 main 병합(커밋 `c7f5fc7`, CI 성공))
- 실험 코드는 `backend/src/test/java/com/bantero/stage3/`(`X1`~`X7`, `RSql`, `RExperimentBase`)뿐이며 운영 코드·운영 마이그레이션은 바꾸지 않았다. 모두 후보 스키마(테스트 리소스) 위에서 직접 연결 세션으로 실행했다. 세션에는 `lock_timeout=10s` 를 둬서 멈춤이 55P03 실패로 드러나게 했다.
- 기록: 실행 SQL·영향 행 수·락 대기(`pg_stat_activity` 표본)·최종 상태·교착(`pg_stat_database.deadlocks` 증가와 40P01)·실패.
- 로컬 전체 `./gradlew clean build` 392개 통과(실패·오류·건너뜀 0). CI(Linux)는 실행하지 않았다.
- **관찰 범위**: 이 PostgreSQL 17.11, READ COMMITTED, 해당 SQL 형태, 해당 세션 구성, 해당 반복 횟수. 교착 부재의 증명이 아니다. 아래 "검증하지 않은 것"을 참고.

| 실험 | 구성 | 관찰 | 결론의 한계 |
|---|---|---|---|
| **X1** claim(D→E) 대 등록 락 사이클 | 4세션(S1 claim: 작업 잠금→(c) day1→(d) day2, S2·S3 등록 day2, S4 지연 등록 day1), 한도 L=5, 무작위 지연, **200라운드** | 락 대기가 관찰된 라운드 142, 최대 동시 대기 3세션, **교착 0**(`deadlocks` 증가 0, 40P01 0), 실패·멈춤·I4/I5 위반 0. 대기한 문장: 예산 (a)/(d) upsert, (c) 해제 UPDATE. 결과 분포: S1 이 BUDGET_LIMIT 136회(S2·S3 가 먼저 day2 슬롯을 차지), S1 CLAIMED 64회(S2·S3 중 하나 NOT_SCHEDULED) | 200라운드·4세션에서 교착이 관찰되지 않았다. 5개 이상 세션·다른 순서 조합·장시간은 미검증. **R 의 락 사이클 부재는 증명이 아니다** |
| **X2** 40세션 동시 등록 | 한도 30, 행 없이 시작(첫 행 생성 경쟁 포함), **20라운드**, 직접 연결 40개 | 매 라운드 **작업 30·거절 10·예약 30**, SQL 오류·교착 0, 최대 동시 대기 39세션, I4/I5 유지 | 20라운드. 다른 한도·세션 수는 미검증. T안의 오버슈트(E4)는 R 채택으로 실행하지 않았다 |
| **X4** SKIP LOCKED 와 완료 중 행 | 완료 fenced UPDATE 보류 중 복구 pick | 보류 중 pick **0행·대기 없음**(0ms), 완료 커밋 뒤 0행(SUCCEEDED), 완료 롤백 뒤 pick 이 행을 다시 고름(RUNNING), SKIP LOCKED 없는 pick 은 대기 후 재평가로 0행 | 작업 행 하나·2세션 |
| **X5** 삭제 대 claim→완료(P1 창) | 자연 타이밍 200 + 지연 삽입(0~3ms) 200라운드. 트리거는 락 없이 읽고 완료는 `FOR SHARE` | 자연: A(호출 전 취소·소비 0) 47 / **B(소비 후 완료에서 취소·소비 1) 112** / C(성공) 41. 지연 삽입: A 38 / B 80 / C 82. **이상 상태 0, 교착 0**, I4/I5 유지. 락 대기 표본 38/5938: 삭제 UPDATE 와 완료의 `FOR SHARE` 가 서로를 기다림 | **B 가 관찰됨 → P1 은 최선 노력이며 이미 소비된 호출을 소급 취소하지 않는다**(승인된 의미와 일치). 분포는 타이밍·머신에 따라 달라진다 |
| **X6** B1 정리 대 claim·낡은 워커·EXPLAIN | 정리 대상 `QUEUED & attempt=MAX` 직접 시딩. 6개 시험 | 두 claim 동시: 한쪽이 정리하는 동안 다른 pick 은 **0행·대기 없음**, 커밋 뒤 FAILED 한 번만. 정리 롤백 뒤 행이 다시 후보가 되어 정리됨. 낡은 fenced Transient 는 정리 중·후 **0행·대기 없음**. 정리 대상을 잠근 동안 정상 행 claim **막힘·교착 없이** 성공(1ms). **금지된 단순 제외는 3회 poll 뒤에도 QUEUED 유지**. EXPLAIN: 4000행(QUEUED 10) 테이블에서 pick 이 `ix_ai_reply_jobs_claim` 사용 | 2세션·작은 행 수. 계획은 통계(analyze) 상태에 의존. RUNNING 만료 분기는 이 인덱스가 덮지 못하는 기존 미결 |
| **X7** 자정 backlog 대 신규 등록 | day1 한도 30 꽉 채운 backlog 30개, 자정 뒤 신규 30/10/0 건, 순차와 동시 8스레드 | 신규 30 → backlog 30개 전부 `FAILED(BUDGET_LIMIT)`, 신규 10 → 20 CLAIMED / 10 FAILED, 신규 0 → 30 CLAIMED. day1 예약 항상 0 으로 해제, I4/I5 유지, 순차와 동시 결과 동일 | F7·N4 재현(정책으로 수용). 날짜는 파라미터로 고정(실제 `Clock` 미사용) |
| **X3** | S 의 소비 이전 크래시 정산 | **보류**(S 미채택) | 실행하지 않았다 |

### 검증하지 않은 것 (최종 검증 완료가 아님)
- 5개 이상 동시 세션의 락 사이클(X1 은 4세션), 장시간 반복, 다른 PostgreSQL 버전·격리 수준.
- 실제 워커·claim·complete·등록 서비스 코드(아직 없음). 실험은 SQL 수준이다.
- `Clock`(앱 시간) 대 DB 시계 혼용, 호출 timeout 강제를 위한 별도 스레드 구조, 다중 인스턴스.
- RT-40~72 와 RT-73~84 는 모두 미작성이다. 이 실험은 RT 를 대체하지 않는다.

## 5. F4 운영·복구 정책 (**단계적 도입 승인**, 상세는 `stage3-f4-claim-failure-design.md`)
> 2026-10-31 CEO 가 F4 를 **단계적 도입**으로 승인했다(작업별/시스템 오류 구분, 롤백과 독립된 실패 기록, 식별 불가 예외 비집계, 3회·1분·5분 backoff, 3회 도달 시 `FAILED(CLAIM_FAILED)` 와 같은 트랜잭션 예약 해제, 재선택 방지 설계, 시스템 오류는 서킷, `BUDGET_INCONSISTENT` 분리·경고·조사·임의 보정 금지, 로그에 phase·SQLState·예외 클래스명 허용). **`claim_failure_count` 와 재선택 시점 저장 방식은 CTO 설계 뒤 CEO 가 확정하며 운영 스키마는 바꾸지 않는다.** 아래는 이전 CTO 제안 원문이고, 승인 조건에 맞춰 수정·구체화한 최신 설계는 `stage3-f4-claim-failure-design.md` 이다(미확정 항목과 `[미검증]` 표시 포함).
문제: claim 트랜잭션 예외는 전부 롤백되고 `attempt_count` 도 오르지 않아 같은 작업이 매 폴링 반복 실패할 수 있다. 단일 스레드 워커에서는 가장 오래된 poison 작업이 매번 먼저 잡혀 **뒤의 정상 작업이 굶는다(앞줄 막힘)**. R 에서는 QUEUED a=0 이 CHECK 상 예약 D 를 쥐므로 한도 슬롯 1개가 영구 보유된다.
PostgreSQL 은 SQL 오류 시 트랜잭션이 abort(25P02)되므로 claim 안에서 예외를 잡고 계속할 수 없다. 실패 기록은 claim 밖의 새 트랜잭션에서만 가능하다.
| 분류 | 예 | 처리 |
|---|---|---|
| A 일시·인프라 | 연결 끊김, 풀 타임아웃, 쿼리 취소, 교착, 락 대기 초과 | 세지 않음. 스케줄러 backoff·서킷 |
| B 시스템 결정적 | 스키마 불일치, 코드 결함(서로 다른 jobId 에서 같은 오류) | 세지 않음. 서킷 오픈·ERROR 알람 |
| C 공유 예산 자원 오류 | 예산 UPDATE 의 SQL 예외 | 세지 않음. 서킷 + 알람. 0행은 BUDGET_INCONSISTENT |
| D 작업 귀속 데이터 결함(poison) | 해당 작업만 트리거 읽기·작업 UPDATE 에서 반복 예외 | **센다** |
| E PICK 단계 예외 | 어떤 행인지 모름 | 세지 않음. 서킷 |
| F 불명 | 분류 못 한 예외 | 기본 귀속(D) `[결정 필요]` |
후보 비교(CTO): (a) 예외 시 attempt 증가는 `attempt_count`=총 시도 횟수 정의와 I5 를 깨므로 **기각**. (b) `claim_failure_count` + 상한, (c) 롤백과 분리된 실패 기록 트랜잭션, (d) 지수 backoff, (e) 서킷·스케줄러 중지.
**CTO 권고(제안)**: (b)+(c)+(d)+(e). 귀속 예외만 `claim_failure_count`(후보 V2 에 컬럼 추가 필요) 에 센다. 상한 3회(제안) 도달 시 `FAILED(CLAIM_FAILED)`(새 내부 코드 제안, 공개 매핑은 기본 규칙으로 `GENERATION_FAILED`), a=0 이면 **같은 트랜잭션에서 예약 D 를 해제**(작업 UPDATE → 예산 `(c)` 순서, 해제가 0행이면 롤백). backoff 1분·5분(제안). 10분 창에서 종결이 M 건 초과하면 대량 닫기 방어로 서킷 오픈. 전이: QUEUED a=0 귀속 예외 → QUEUED 유지·count+1·`next_attempt_at=now+backoff`(D 유지, 최대 약 6분 보유) → 상한 도달 → FAILED(CLAIM_FAILED)·D=null·reserved −1. 정산 R·P1 을 전제로 하며 `limit_calls` 스냅샷에는 의존하지 않는다.
운영: 알람 기준(CLAIM_FAILED 종결 ≥1, 서킷 오픈, BUDGET_INCONSISTENT, ATTEMPTS_EXHAUSTED, 대량 닫기 방어, 오래된 QUEUED/RUNNING 백스톱 SQL), 수동 복구 절차(작업 행 UPDATE 먼저·예산 행 나중, 둘 다 1행일 때만 commit, 감사 I4·I5), 로그 허용 항목에 phase·SQLState·예외 클래스명 추가 여부 `[결정 필요]`(원문 메시지와 본문·프롬프트는 계속 금지).
시험 제안 RT-73~84 는 `stage3-regression-test-plan.md` 에 모두 미작성으로 등록했다.
CEO 결정 대기: (b)+(c)+(d)+(e) 조합과 후보 V2 컬럼 추가, `CLAIM_FAILED` 이름, 분류 규칙과 상수(상한·backoff·M·K·창), BUDGET_INCONSISTENT 를 즉시 종결 특수형으로 통합하고 I4 어긋남을 감사로 보정하는 것, 로그 허용 항목 확장.

## 6. 아직 확정하지 않은 것
- `limit_calls` 스냅샷, F4 의 스키마(`claim_failure_count`·재선택 시점 저장 방식)·안전 식별 해석·BUDGET_INCONSISTENT 작업 상태·종결 가드 수치(`stage3-f4-claim-failure-design.md` §13), 세부 상태 전이 SQL, `INVALID_OUTPUT` 명칭 유지(CEO 2026-11-01), 로그 허용 항목 확장.
- ADR 0008 최종 승인: 동시성 실험, claim 예외 처리, 정산·복구 불변식 검증 결과를 보고한 뒤 CEO 가 판단한다.
- 후속: 실험 코드의 push·PR(건별 승인), 워커·정산·복구 구현은 시작하지 않음.
