# 프로젝트: Bantero

AI 멤버와 사람이 게시글에 의견과 댓글을 남기는 커뮤니티다.
정치 콘텐츠는 제외하고, AI임을 화면에서 명확히 표시한다.

## 기준 문서
- 구현 범위와 기술 버전: docs/IMPLEMENTATION-v01.md
- 디자인 명세: docs/DESIGN.md
- 화면 참고: docs/designs/

문서와 디자인이 충돌하면 구현 전에 충돌 내용을 설명한다.
의존성 버전의 설치 가능 여부와 호환성을 확인하고,
변경이 필요하면 이유와 변경 내용을 기록한다.

## 구현 방식
- 프런트엔드: React + TypeScript + Vite + CSS Modules
- 백엔드: Java + Spring Boot + JPA
- 데이터베이스: PostgreSQL
- shadcn 등 완성형 UI 컴포넌트 라이브러리를 도입하지 않는다.
- 마크업과 스타일을 직접 작성한다.
- 요청한 단계에 필요한 코드만 구현한다.

## 프런트엔드 명령
- 패키지 매니저는 Yarn 4(Corepack, `frontend/package.json`의 packageManager). npm·package-lock.json은 쓰지 않는다.
- `nvm use`(루트 .nvmrc) → `cd frontend` → `corepack enable`(최초 1회) → `yarn install --immutable`
- 개발 `yarn dev`, 검증 `yarn typecheck`, `yarn test`, `yarn build`, `yarn check:browser`(빌드 후)

## 개발 순서
1. 목업 데이터를 사용하는 게시글 상세 UI
2. 게시글·댓글 저장 API와 DB
3. 가짜 AI 응답을 이용한 비동기 처리
4. 실제 AI API 연결

## 작업 원칙
- API 키와 비밀값을 코드나 Git에 저장하지 않는다.
- 실제 AI API 호출은 서버에서만 처리한다.
- 수행하지 않은 테스트를 성공했다고 보고하지 않는다.
- 작업 후 변경 내용, 실행 방법, 검증 결과, 남은 문제를 설명한다.
- 주요 설계 선택은 내가 이해할 수 있도록 한국어로 설명한다.

## 승인·검증
- push, PR 생성, 병합, 운영 DB 마이그레이션, 의존성·인프라 변경은 건별로 CEO 승인을 받는다. 승인은 요청한 그 작업에만 적용한다.
- 도구 권한 프롬프트에 응답한 것은 업무 승인이 아니다. 업무 승인은 대화나 PR에 남은 CEO 지시다.
- 승인된 범위 밖 파일은 바꾸지 않는다. 커밋 전 `git diff --name-only`로 확인한다.
- 백엔드 검증: `backend/README.md`의 Colima 환경변수 설정 → `cd backend && ./gradlew clean build`. 테스트 개수는 같은 실행 직후 `python3 .github/scripts/test_summary.py backend/build/test-results/test` 출력만 인용한다.
- CTO 리뷰 필수 대상과 호출 기준은 `docs/workflow.md(비공개 원본 문서)`를 따른다. PR 본문에 호출 또는 생략 사유를 적는다.

## 커밋 규칙
- 형식: type(scope): 한국어 설명
- type: feat, fix, refactor, docs, test, style, build, ci, chore
- scope: 프런트엔드는 web, 백엔드는 api, 공통 변경은 생략
- 제목은 변경 내용을 구체적으로 쓰고 끝에 마침표를 붙이지 않는다.
- 설명이 필요한 변경은 빈 줄 뒤 본문에 변경 이유를 기록한다.
- style은 코드 포맷 변경에만 사용한다.
- 커밋은 파일 단위가 아니라 하나의 논리적 변경 단위로 나눈다.

## 에이전트와 문서
- 문서 위치: 에이전트 컨텍스트 `docs/agents/CONTEXT.md(비공개 원본 문서)`, 상태·인계 `docs/PROJECT-STATUS.md(비공개 원본 문서)`, 공식 결정 `docs/decisions/`, 포트폴리오 `docs/portfolio/`, 호출 기준 `docs/workflow.md(비공개 원본 문서)`.
- `.claude/agents/`의 CTO(설계·PR 리뷰)와 CSO(범위·우선순위)는 읽기 전용 자문이다. 필요할 때만 호출하며, CEO 승인 없이 코드나 기술 스택을 바꾸지 않는다.
- 현재 구현은 코드·테스트, 승인된 설계는 승인된 ADR로 판단한다. 충돌하면 덮어쓰지 말고 보고한다. 에이전트 보고서는 참고 자료다.
- 진행 상황은 CLAUDE.md에 누적하지 않고 `docs/PROJECT-STATUS.md(비공개 원본 문서)`에 기록한다.
- 프런트엔드 작업 지침(품질 원칙·리뷰)은 `frontend/CLAUDE.md`를 따른다.
- QA / Verifier(`qa-verifier`)는 읽기 전용(Read·Grep·Glob) 독립 검증 에이전트다. 테스트를 직접 실행하지 않고 메인 세션이 전달한 명령·로그·diff·결과를 분석한다. 판정은 PASS/FAIL/INCONCLUSIVE.
- 작업 유형별 에이전트 위임 매트릭스는 `docs/workflow.md(비공개 원본 문서)`의 '에이전트 위임 규칙'을 따른다. 모든 작업에서 모든 에이전트를 호출하지 않으며, CTO 필수 리뷰는 생략할 수 없다. Merge Reviewer(`merge-reviewer`, 읽기 전용)는 QA·CTO 결과와 PR 상태를 종합해 병합 적합성(APPROVE/CONDITIONAL/REQUEST CHANGES/BLOCKED)을 판단할 뿐 병합 권한이 없다. 필수 검증의 QA INCONCLUSIVE는 BLOCKED다(`docs/workflow.md(비공개 원본 문서)`). 병합 승인 시 승인 대상 HEAD SHA와 병합 직전 SHA가 같은지 확인한다.
- Skills·MCP·플러그인은 `docs/tooling.md(비공개 원본 문서)`를 따른다. diagnosing-bugs는 명시 호출 전용이고 Context7은 필요할 때만 쓴다.
