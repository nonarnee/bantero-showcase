# ADR 0010: AI 모드 기본값은 off 이고 local 프로파일에서만 stub 을 켠다

- 상태: 승인
- 날짜: 2026-10-30
- 승인자(CEO) / 승인일: CEO / 2026-10-30

## 배경
`IMPLEMENTATION-v01.md` §8.2 는 `AI_MODE=stub` 를 기본으로 제안했다. 비로컬 환경에서 기본값이 stub 이면 고정된 가짜 AI 댓글이 공개될 수 있다. CTO 설계 검토(2026-10-30)가 이 충돌을 지적했다.

## 대안
| 대안 | 장점 | 단점/비용 | 위험 |
|---|---|---|---|
| C1. stub 기본 | 어디서나 바로 동작 | 비로컬에서 가짜 AI 댓글 공개, 기존 시험에서 워커를 따로 꺼야 함 | 사용자에게 가짜 응답 노출 |
| C2. off 기본, local 프로파일에서만 stub | 운영·테스트 기본이 꺼짐이라 기존 동작 불변 | local 에서 켜는 설정 필요 | 설정 누락 시 AI 답글이 안 생김(fail-closed) |

## 결정
C2 를 채택한다. `bantero.ai.mode`(환경변수 `AI_MODE`)의 기본은 `off` 이고 `stub` 은 local 프로파일에서만 켠다. `real` 은 명시적 전환이며 6단계 범위다. 워커 활성(`bantero.ai.worker.enabled`)도 기본 false 다.

## 영향
- `IMPLEMENTATION-v01.md` §8.2 개정(같은 PR 에서 반영).
- 계약 `docs/contracts/stage3-api-db.md` §0 D1, §4.
- 구현 PR 에서 `AI_MODE` 환경변수와 `bantero.ai.mode` 속성의 대응을 README 에 정리한다.

## 미확정·미검증
설정 키는 아직 코드에 없다(구현 PR). 비로컬 AI actor 보장은 별개 결정(계약 D7).

## 검증
구현 PR 에서 off 기본일 때 기존 350여 개 시험이 영향을 받지 않는지와, off 에서 작업이 만들어지지 않는지를 시험한다.
