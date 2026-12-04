# ADR 0009: aiReply 응답 계약, stub 표식, AI 모드 기본값

- 상태: 승인
- 날짜: 2026-10-30
- 승인자(CEO) / 승인일: CEO / 2026-10-30 (`{comment, aiReply}`, `Comment.generation`, `resultComment`. 모드 기본값은 ADR 0010 으로 분리·승인)

## 배경
등록 응답에 AI 작업 상태를 담아야 하고, stub 응답은 개발용임을 표시해야 한다(IMPLEMENTATION §8.4). ADR 0003 은 멱등 응답 스냅샷을 보관하지 않는다.

## 결정
- AI 모드는 `off` 기본, local 프로파일에서만 `stub`(ADR 0010 으로 분리·승인). 비로컬에서 가짜 AI 댓글이 공개되지 않는다.
- 등록 응답은 `{comment, aiReply}`. 트리거가 아니면 `aiReply=null`. 예산으로 작업이 만들어지지 않으면 `{jobId:null, status:"NOT_SCHEDULED", reason:"BUDGET_LIMIT"}`(최초 201 에서만).
- 멱등 재생 200(D6): 작업 행의 현재 상태로 `aiReply` 를 만들고, 작업이 없으면 null. 재생 경로에서는 작업을 만들지 않는다.
- 댓글에 `generation: null|"STUB"` 추가. 진실은 DB `model_id`. 본문 접두어는 데이터 오염이라 쓰지 않는다. `source`(Post 의 외부 출처 개념)와 섞지 않는다.
- 작업 응답에 완료 시 `resultComment`(Comment 객체) 포함.
- **조건: 응답은 DB 의 실제 상태와 일치해야 한다.** 응답용으로 따로 만든 상태를 쓰지 않는다.
- stub 시나리오 주입은 설정으로 한다(D8: `bantero.ai.stub.scenario`, `delay-ms`. 사용자 본문 마커 미사용).

## 공개 실패 코드와 오류 (CEO 승인 2026-10-31)
- 작업 응답의 `failureCode` 와 재생 200 의 `aiReply.reason`(FAILED 일 때)은 **공개 코드**다: 내부 `TRANSIENT_ERROR`·`PERMANENT_ERROR`·`ATTEMPTS_EXHAUSTED`·`LEASE_EXPIRED` → `GENERATION_FAILED`, `BUDGET_LIMIT` → `BUDGET_LIMIT`. 재생에서 FAILED 가 아니면 `reason` 은 `null`. 내부 재시도·lease 정보와 공급자 원문 오류는 응답에 넣지 않는다. 다른 내부 코드의 매핑은 미승인이며 계약 쪽 제안서에 있다.
- 소유자가 아닌 작업과 존재하지 않는 작업은 같은 404(`error.code` = `JOB_NOT_FOUND`).

## 알려진 한계 (승인 시 명시)
- 최초 201 에서만 주는 `NOT_SCHEDULED/BUDGET_LIMIT` 안내는 재생 200 에서 사라질 수 있다(`aiReply=null`). 응답 유실 후 같은 키로 재전송하면 클라이언트가 예산 초과 안내를 못 본다.
- 재생의 `aiReply.status` 는 작업의 현재 상태라 QUEUED 외에 RUNNING·SUCCEEDED·SKIPPED·CANCELLED·FAILED 도 나올 수 있다.

## 영향
외부 응답 형태 변경(CEO 승인됨). 프런트 응답 파서는 필요한 키만 읽어 미지 필드를 무시하는 구조라(코드 확인) `generation`·`aiReply` 추가가 기존 화면을 깨지 않는다. 시험은 구현 PR 에서 추가한다. 계약 `stage3-api-db.md` §5.

## 남은 확인 (CEO 결정 대기, 승인 범위 밖)
- ~~재생에서 허용하는 `aiReply.status` 값 집합~~: 해결(CEO 2026-10-31) — 작업 상태 6종 전체, `reason` 은 FAILED 에서만 공개 코드.
- ~~`mode=off` 일 때 응답~~: 해결(CEO 2026-10-31) — `aiReply=null` 확정. `generation` 은 `model_id` 의 `stub-` 접두어 규약으로 판정(조건부 승인, 계약 §5).
- 재생 시 예산 안내 미보존의 UX 영향. 스레드 20개 초과 시 AI 답글 위치는 프런트 PR 에서 확인.

## 검증
등록·재생·작업 조회 API 시험(후속 PR), 프런트 파서 시험. 응답과 DB 상태의 일치는 API 시험에서 응답을 DB 직접 조회와 대조해 확인한다(미작성).
