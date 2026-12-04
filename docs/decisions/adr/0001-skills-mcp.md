# ADR 0001: Skills·MCP 도입 범위

- 상태: 승인
- 날짜: 2026-10-28
- 승인자(CEO) / 승인일: CEO / 2026-10-28

## 배경
프런트 1단계만 구현됐고 백엔드는 시작 전이다. 후보 도구 11개를 원본 SKILL.md/README로 조사했다.

## 대안
| 대안 | 장점 | 단점/비용 | 위험 |
|---|---|---|---|
| 후보 전체 설치 | 기능이 많다 | 자동 호출·컨텍스트 증가, 내장 기능·CTO와 중복 | 권한 확대(playwright `eval`/`attach`), 스택 충돌(frontend-design) |
| **Context7 + diagnosing-bugs만 설치(선택)** | 버전 문서 확인, 디버깅 절차 보강. 낮은 부담 | 나머지는 나중에 재평가 | Context7 외부 전송, 무키 한도 미확인 |
| 설치 안 함 | 부담 없음 | 최신 버전 문서 확인이 약함 | — |

## 결정
Context7(프로젝트 범위, 인증 없음)과 diagnosing-bugs(명시 호출 전용, 원본 SHA 고정)만 설치한다. 나머지 판정과 재평가 시점은 `docs/tooling.md(비공개 원본 문서)`에 둔다.

## 영향
`.mcp.json`, `.claude/skills/diagnosing-bugs/`, `docs/tooling.md(비공개 원본 문서)`. 소스·의존성 변경 없음. 제거 방법은 `docs/tooling.md(비공개 원본 문서)`.

## 검증
Context7 문서 조회(Vite `build.target`)와 설치된 Vite 8.3.5 대조, 격리 저장소에서 `/diagnosing-bugs` 진단 실행, CTO·CSO 호출, 프런트엔드 typecheck·test·build. 결과는 PR 설명과 보고서에 있다.
