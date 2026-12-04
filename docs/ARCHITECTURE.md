# 기술 아키텍처 개요

상세 계약은 `docs/IMPLEMENTATION-v01.md`를 따른다. 이 문서는 복제하지 않고 **구현됨 / 계획**만 구분한다. 구현 여부는 코드로 확인하고, 어긋나면 이 문서를 고친다.

## 구현됨 (2026-11-02 기준, 코드로 확인)
- 프런트엔드 `frontend/`: React 19 + TypeScript + Vite + CSS Modules, 게시글 상세 화면(기본은 목업 데이터 `src/data/mockPost.ts`, `VITE_DATA_SOURCE=server` 에서 백엔드 연동: 조회·등록·삭제).
  - 댓글 계층·필터·정렬 순수 함수 `src/features/post-detail/lib/commentView.ts`, 초안 저장 `src/features/post-detail/lib/draftStorage.ts`.
  - 검증: `yarn typecheck`, `yarn test`, `yarn build`, `yarn check:browser`.
- 백엔드 `backend/`: Java 21 + Spring Boot 4.1.2 + JPA + Flyway + PostgreSQL. 패키지 `actor`, `ai`, `auth`, `comment`, `common`, `idempotency`, `post`, `seed`, `thread`, `web`.
  - 엔드포인트(`/api/v1`): `GET /posts/{postId}`, `GET /posts/{postId}/threads`, `GET /comments/{rootCommentId}/replies`, `POST /posts/{postId}/comments`, `DELETE /comments/{commentId}`, `GET /ai-reply-jobs/{jobId}`, `GET /posts/{postId}/ai-reply-jobs`.
  - 3단계(가짜 AI): 등록 트리거와 예산 예약, stub 응답을 만드는 비동기 워커(`ai/`), 작업 조회 API. 기본 `bantero.ai.mode=off`, local 프로파일만 `stub`+워커 활성. 워커는 local 검증 범위이며 운영 사용은 승인되지 않았다.
  - 검증: `./gradlew clean build`(Testcontainers PostgreSQL). 현재 개수와 CI 결과는 `docs/PROJECT-STATUS.md(비공개 원본 문서)` 와 PR 기준이다.

## 계획 (미구현)
- 실제 AI API 연결(4단계)은 서버에서만 호출한다. 현재는 stub 만 있다.
- 운영 인증(현재는 local 프로파일 개발 사용자), claim 반복 예외 처리의 3단계(F4: 종결·예약 해제. 1·2단계는 local 검증 범위로 구현됨).
- 프런트 폴링은 구현됐다(PR #56): 진행 중 작업만 작업별 약 3초 간격으로 읽고 새로고침 뒤 진행 중 작업을 복구한다. **종료된 작업은 새로고침 뒤 복원하지 않고, 복구 목록은 최대 50건이다.** 정책은 ADR 0011 "추가 결정".
- 상세는 `docs/IMPLEMENTATION-v01.md` §8, §9 와 `docs/contracts/stage3-api-db.md`.

## 기술 결정 기록
승인된 결정은 `docs/decisions/adr/` 에 둔다. 2단계 설계 방향은 ADR 0002–0005(승인, 0005 는 범위 한정)와 `docs/contracts/stage2-api-db.md`, 3단계는 ADR 0008–0010(0008 은 2026-11-18 최종 승인, 운영 활성화 승인 아님)과 `docs/contracts/stage3-api-db.md`, 프런트 서버 상태는 ADR 0011 에 있다.
