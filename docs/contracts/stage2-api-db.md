# 2단계 API·DB 계약 (게시글·댓글 저장)

- 상태: **초안**. ADR 0002–0004는 2026-10-28, ADR 0005는 2026-10-29 CEO가 승인했다(0005는 범위가 제한되어 있다 — ADR 참조). 이 문서의 `[제안]`·`[미확정]`은 공식 결정이 아니다. PostgreSQL·Spring 스파이크(2026-10-28~29)로 일부 동작을 실행 확인했고, 확인 범위는 항목마다 표기한다. 표기가 없거나 `[미검증]`인 DB·프레임워크 동작은 사실로 쓰지 않는다.
- 단계 번호: 이 문서의 "2단계"는 CLAUDE.md의 개발 순서 2단계(저장 API·DB), 즉 **백엔드만**이다. `IMPLEMENTATION-v01.md` §10의 3번(마이그레이션·시드·댓글 API·멱등성)에 해당한다. §10의 4번(실제 API 연결, 프런트 연동)은 2단계에 포함하지 않는 후속 단계이며 CLAUDE.md 개발 순서에서의 위치는 `docs/PROJECT-STATUS.md(비공개 원본 문서)`의 열린 쟁점이다.
- 기준: 여기와 `IMPLEMENTATION-v01.md`가 충돌하면 어느 쪽도 덮어쓰지 말고 보고한다. 이 문서는 2단계 범위의 상세 계약이다.
- 근거: `docs/agents/reports/2026-10-28-stage2-backend-cto-review.md(비공개 원본 문서)`, `docs/agents/reports/2026-10-28-stage2-contract-rereview.md(비공개 원본 문서)` (둘 다 참고 자료), ADR 0002–0005, 스파이크 `docs/spikes/RESULTS.md`(실험 코드, 프로덕션 아님), 회귀 테스트 계획 `docs/contracts/stage2-regression-test-plan.md`.

## 표기
| 표기 | 의미 |
|---|---|
| [방향 승인] | CEO가 2026-10-28에 방향을 승인한 결정 |
| [제안] | 이 문서가 구체화한 안. 승인 전 |
| [미확정] | 아직 결정되지 않음. 구현 전 CEO 결정 필요 |
| [검증됨·SQL] | PostgreSQL 17.11에서 SQL로 실행해 확인(`docs/spikes/RESULTS.md`의 ID). **JPA/Spring 통합 검증이 아니다** |
| [검증됨·Spring] | Boot 4.1.2 스파이크 코드의 단일 구성에서 확인. 정식 구현의 통합 테스트로 다시 확인해야 한다 |
| (단일 시나리오) | 두 세션의 특정 인터리빙 한 가지에서만 관찰. 다른 인터리빙·부하·다중 인스턴스로 일반화하지 않는다 |
| [미검증] | 실행하지 않았다. 사실로 쓰지 않는다 |

## 1. 범위 [방향 승인]
- 테이블 4개: `actors`, `posts`, `comments`, `idempotency_requests`.
- 엔드포인트 5개: 게시글 조회, 스레드 목록, 답글 목록, 댓글 등록, 댓글 삭제.
- 3단계로 미룬다(이번에 만들지 않고, 미래용 훅·컬럼도 두지 않는다): AI 작업 테이블, 워커, 예산, 재시도, `/ai-reply-jobs*`, `comments.generated_by_job_id`, 응답의 `aiReply`. 필요해지면 3단계 마이그레이션이 추가한다(응답 필드 추가는 호환 변경이다).
- 제외: 인증(개발 사용자 서버 고정), 인기순, 공감, 429.
  - 위 제외 목록은 2단계 당시 범위의 역사 기록이다. 초대 사용자 베타(B0-β)에서는 인증과 429 가 포함된다. B0-β 접근 계약은 §7 "B0-β 접근 계약"과 §2 오류표가 정하며, B0-β 구현 전까지 현재 구현(개발 사용자 제공자)은 그대로다. 비공개 배포 검증(B0-α)은 §7 "B0-α 비공개 배포 조건"을 따른다(참고, 초안·미승인: `docs/MVP-SCOPE-v02.md(비공개 원본 문서)` §1·§3). 개정 범위는 인증·접근만이다. **[개정 B0-β r2, CEO 결정 2026-12-01 · 미구현]** B0-β 는 읽기 공개·쓰기 인증·이메일 인증 가입(초대 코드)으로 바뀌었다(ADR 0014, §7 "B0-β 접근 계약 개정(2026-12-01)"). 429 는 사용자별 쓰기 제한 외에 계정 API 남용 방지에도 쓴다.

## 2. 공통 규칙
- 기본 경로 `/api/v1`. ID는 UUID 문자열. 시각은 UTC ISO 8601.
- 개발 작성자는 서버가 고정 주입한다. 요청 본문이나 임의 헤더의 사용자 ID를 신뢰하지 않는다(`IMPLEMENTATION-v01.md` §6).
- 오류 형식은 §6의 기존 형식(`error.code`, `message`, `fieldErrors`, `requestId`)을 따른다.

### 오류 코드 [방향 승인: 상태 코드 / 제안: code 이름]
| HTTP | code | 언제 |
|---|---|---|
| 400 | `VALIDATION_ERROR` | 본문 길이·형식 오류, NUL 문자 포함, `limit` 범위 밖 |
| 400 | `IDEMPOTENCY_KEY_MISSING` | `Idempotency-Key` 헤더 누락 |
| 400 | `IDEMPOTENCY_KEY_INVALID` | UUID 형식이 아님 |
| 400 | `INVALID_CURSOR` | 해석할 수 없거나 형식 버전·구조가 틀린 커서, 다른 scope(게시글·`authorKind`·원댓글/답글 목록·다른 원댓글)에서 만든 커서 [방향 승인 2026-10-29] |
| 400 | `REQUEST_REJECTED` | 보안 체인의 방화벽(`StrictHttpFirewall`)이 거절한 요청: 경로 변형(`;` 경로 매개변수, `//`, 인코딩된 `.`·`/` 등), 허용되지 않는 HTTP 메서드(`PROPFIND` 등), 방화벽이 읽은 헤더 값의 제어문자. 모든 프로파일, 판정 순서는 415 → 413 → 이 400 → 401, 오류 형식은 §6 과 같고 경로·헤더 값은 응답·로그에 남기지 않는다 **[B0-β PR-1(a) 구현 2026-12-02, code 이름은 계약 §7 개정 R4 에 따라 구현 PR 이 정함]**. 컨테이너(Tomcat)가 먼저 거절하는 `%2F` 등은 앱에 닿지 않아 이 형식이 아니다 |
| 401 | `UNAUTHENTICATED` | 현재 사용자가 없는 상태의 쓰기 요청(local 이 아님) [방향 승인 2026-10-29, code 이름은 제안·구현됨]. 핸들러가 정해진 뒤 컨트롤러·인자 해석·본문 파싱보다 먼저 판정하며(매핑 단계의 405 메서드 불일치와, 서블릿 필터가 먼저 판정하는 415 Content-Type 불일치·413 크기 초과는 이보다 앞서 나온다. **익명이어도 JSON 이 아닌 쓰기 요청은 401 이 아니라 415 다** [CEO 승인 2026-10-30, 실제 HTTP 시험으로 고정]) `WWW-Authenticate` 는 인증 스킴이 없어 보내지 않는다. [개정 B0-β, CEO 결정 2026-11-23 · 미구현] 이 행은 현재 동작이며 B0-α 에서 그대로 유효하다. B0-β 에서는 쓰기만이 아니라 **모든 요청**(GET·HEAD·OPTIONS·미등록 경로·405 경로 포함)이 필터 단계에서 401 이며, 415→413 이 401 보다 앞서는 순서는 유지한다(§7 "B0-β 접근 계약" 항목 1·4) **[개정 B0-β r2, CEO 결정 2026-12-01 · 미구현]** 위 "B0-β 에서는 모든 요청 401"은 대체됐다: B0-β 에서도 공개 읽기 API(§7 개정 항목 R1)는 익명 허용이고, 그 밖의 요청(계정 API(§7 개정 R4)를 제외한 쓰기·삭제·AI 작업 조회·미등록 경로·OPTIONS·외부 `/error`, 공개 목록 경로라도 경로 변수가 UUID 형식이 아닌 요청)만 익명 401 이다. 415→413 선행은 유지. **[B0-β PR-1(a) 구현 2026-12-02]** `local` 이 아닌 프로파일에서 위 익명 401 범위를 Spring Security 체인이 판정한다(본문·메시지 동일, `WWW-Authenticate`·Set-Cookie 없음). 계정 API(R4)는 아직 없다. `local` 은 현행 그대로다 |
| 403 | `FORBIDDEN` | 본인이 아닌 댓글·AI 댓글 삭제(소유권). [개정 B0-β, CEO 결정 2026-11-23 · 미구현] 익명의 404→401 규칙(경로·자원 존재를 익명에게 가림)과 §3.4 의 403/404 구분 수용(승인 사용자 대상)은 서로 다른 주체 대상이라 충돌하지 않는다 |
| 403 | `CSRF_REJECTED` | 인증된 사용자의 쓰기 요청에 CSRF 토큰이 없거나 틀림(계약 §7 개정 R3·R7). 익명의 CSRF 실패는 이 코드가 아니라 401 `UNAUTHENTICATED` 다 **[B0-β PR-1(a) 구현 2026-12-02: 판정만 구현. 로그인이 아직 없어 운영에서는 나오지 않고 시험용 인증 사용자로만 확인]** **[B0-β PR-1(b-2) 구현 2026-12-03]** 로그인이 생겨 운영에서도 나온다. 계정 API(`/auth/**`)의 같은 출처 검사 거절(Origin 불일치·Origin 과 `Sec-Fetch-Site: same-origin` 이 모두 없음·Origin 2개·제어문자)도 이 코드다(R4). 정지 계정의 로그아웃에서 토큰이 없거나 틀리면 `ACCOUNT_SUSPENDED` 가 아니라 이 코드다(로그아웃은 정지 예외 경로) |
| 401 | `LOGIN_FAILED` | **[B0-β PR-1(b-2) 구현 2026-12-03]** `POST /api/v1/auth/login` 실패. 없는 계정·틀린 비밀번호·72바이트 초과 비밀번호·형식 오류 이메일·빈 본문·null 필드·로그인 지연(허용 시각 전) 모두 같은 code·message 이고 세션·Set-Cookie 를 만들지 않는다(계정 존재·지연 여부를 응답 code·본문으로 구분할 수 없음. 지연 중에는 비밀번호를 평가하지 않아 응답이 빠르다 — §7 "PR-1(b-2) 구현 상태" (3)). 깨진 JSON 은 기존 400 `VALIDATION_ERROR` |
| 403 | `ACCOUNT_SUSPENDED` | **[B0-β PR-1(b-2) 구현 2026-12-03]** `suspended_at` 이 있는 계정의 인증 필요 요청(쓰기·삭제·인증 필요 읽기). 공개 읽기·`/auth/me` 에서는 정지 세션을 지우고 익명으로 처리하며, 로그아웃은 허용한다(결정 H). 로그인에서는 비밀번호가 맞은 뒤에만 이 코드가 나온다(세션을 만들지 않음). 판정 순서: 401 다음, `CSRF_REJECTED` 앞(토큰이 없어도 정지가 먼저) |
| 403 | `ACCOUNT_NOT_APPROVED` | [개정 B0-β, CEO 결정 2026-11-23 · 미구현] 인증은 됐으나 승인되지 않았거나 비활성인 계정, 또는 승인됐지만 대응하는 HUMAN `actors` 행이 없는 계정. 소유권 403 `FORBIDDEN` 과 코드를 분리한다(code 이름은 제안, 후속 계약에서 최종 확인). 로그에 사용자 식별자·본문을 남기지 않는다 **[개정 B0-β r2, CEO 결정 2026-12-01 · 미구현]** 운영자 승인 개념이 없어져 이 행은 쓰지 않는다. 대신 403 `ACCOUNT_SUSPENDED`(운영자가 정지한 계정의 인증 필요 요청)와 403 `CSRF_REJECTED`(인증 사용자 쓰기의 CSRF 토큰 불일치, 계정 API 의 교차 출처)를 둔다(코드 이름 제안, ADR 0014). |
| 404 | `POST_NOT_FOUND` | 게시글 없음 |
| 404 | `COMMENT_NOT_FOUND` | 삭제 대상 댓글 없음, 루트가 아닌 ID(답글 ID)로 답글 목록 조회 [방향 승인 2026-10-29] |
| 404 | `REPLY_TARGET_NOT_FOUND` | 부모 댓글이 없거나 **다른 게시글의** 댓글 |
| 404 | `NOT_FOUND` | 없는 경로 [제안·구현됨, 외부 계약 형태 불변] |
| 405 | `METHOD_NOT_ALLOWED` | 허용되지 않는 메서드 [제안·구현됨] |
| 409 | `REPLY_TARGET_DELETED` | 삭제된 부모에 답글 |
| 409 | `IDEMPOTENCY_CONFLICT` | 같은 키에 다른 요청 |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | 쓰기 API 는 JSON 전용이다 [CEO 승인 2026-10-30, 구현됨]. 본문이나 Content-Type 이 있는 쓰기 요청(GET·HEAD·OPTIONS 외)은 Content-Type 이 정확히 하나이고 `application/json`(대소문자·`charset` 등 파라미터 허용)이어야 한다. form·multipart·`text/plain`·`application/json5`·`*+json`·와일드카드·잘못된 `charset`·타입 중복·본문이 있는데 타입이 없는 요청은 모두 415 다. **본문을 읽거나 버퍼링하지 않고 헤더만 보고 크기 상한(413)·인증(401)보다 먼저** 거절하며 `Connection: close` 로 닫는다. 본문도 Content-Type 도 없는 요청(DELETE 등)은 통과한다. code·message 는 Spring 이 내던 기존 415 와 같다 |
| 413 | `PAYLOAD_TOO_LARGE` | 쓰기 요청 본문이 16 KiB 를 넘음 [CEO 승인 2026-10-30, 구현됨]. Content-Length 가 넘으면 본문을 읽지 않고, 길이를 모르는(chunked) 본문은 읽는 도중 넘는 순간 거절한다. 인증(401)·본문 파싱보다 먼저 판정한다 |
| 500 | `INTERNAL_ERROR` | 내부 오류. 상세는 서버 로그, 본문은 로그에 남기지 않음 **[B0-β PR-1(b-2) 구현 2026-12-03]** 세션이 있는 요청의 계정 재확인 DB 조회가 실패하면 공개 읽기·`/auth/me`·로그아웃을 포함한 모든 요청이 401·403 판정보다 **먼저** 이 500 이다(fail-closed, 세션은 유지). 본문은 이 표의 형식이며 Boot 기본 오류 형식(timestamp·path)이 아니다. 로그에는 예외 클래스 이름만 남긴다 |
- **429는 현재 미지원**이다. 서버는 429를 반환하지 않으며 사람 요청 제한은 구현하지 않는다. [개정 B0-β, CEO 결정 2026-11-23 · 미구현] B0-β 에서는 사용자별 쓰기 요청 제한 초과에 429 를 쓴다(오류표 행 예약만 하며 코드 이름·한도 값·구현은 별도 승인, `MVP-SCOPE-v02.md` §11 게이트 4). **[개정 B0-β r2, CEO 결정 2026-12-01 · 미구현]** 429 는 인증 사용자 쓰기 제한(`RATE_LIMITED`, 제안)과 가입 완료 남용 방지에 쓴다. 가입 요청·재설정 요청의 제한 초과는 202 유지(메일 미발송, 열거 방지) 또는 429 중 구현 단계에서 CEO 가 정한다. 로그인 실패는 429 가 아니라 같은 401 응답에 지연을 더한다. 키·위치는 ADR 0014, 값은 구현 단계에서 CEO 확인. **[정정 2026-12-02, ADR 0014 승인 조건]** 가입 요청 제한 키는 IP·정규화 이메일과 함께 초대 코드를 포함한다(소비 전 초대 코드 하나로 여러 주소에 메일을 보내는 증폭 방지).
- `requestId`: 서버가 요청마다 UUID 를 만들어 MDC·`X-Request-Id` 헤더·오류 본문에 쓴다. 클라이언트 값은 무시한다 [구현됨·GET /posts/{postId}, 메인 세션 결정: 외부 계약 형태를 바꾸지 않는 세부].

## 3. 엔드포인트

### 3.1 GET /posts/{postId}
```json
{ "id":"…", "title":"…", "category":"…", "body":"…", "isSample":true,
  "author":{"id":"…","name":"…","kind":"HUMAN","avatarUrl":null},
  "source":null, "createdAt":"…",
  "commentCounts":{"human":0,"ai":0,"total":0},
  "threadCounts":{"all":0,"human":0,"ai":0} }
```
- `commentCounts`: 삭제되지 않은 모든 댓글(원댓글+답글)의 작성자 종류별 수와 합 [기존 계약 유지].
- `threadCounts` [방향 승인]: 서버 집계. `all`=원댓글 수, `human`/`ai`=원댓글 작성자 종류별 수. **삭제된 원댓글도 포함**(자리표시자로 남으므로, §1.1과 같은 의미). `all = human + ai`.
- 필드 형태 [제안·미확정]. 프런트 UI 사용 여부를 확인한 결과:

| 필드 | 프런트 사용 | 2단계 저장·응답 안 |
|---|---|---|
| `title` | `PostHeader` | 저장·응답 |
| `category` | `PostHeader.tsx:9`에서 표시 | `posts.category` 저장, 응답에 포함. 값은 시드가 정한다: `'취미·기기'`(목업 값, CEO 2026-10-30) [구현됨] |
| `body` ↔ `authorOpinion` | `AuthorOpinion`이 표시. 목업 `authorOpinion`은 §4 시드 게시글 본문과 같은 문장 | 서버 필드는 `body` 하나. **프런트 `Post` 타입 이름을 `body`로 통일한다**(CEO 2026-10-30, 어댑터 번역 없음. 컴포넌트 `AuthorOpinion`·문구는 유지, 구현은 연동 단계) |
| `source` | `PostDetailPage.tsx:100`에서 null이면 카드 미표시 | `posts.source_label`, `posts.source_summary`(nullable). **시드는 샘플 표기를 DB 에 저장한다**(CEO 2026-10-30): `is_sample=true`, `source_label='디자인 샘플 · 실제 기사가 아닙니다'`, `source_summary`=목업 요약(실제 출처·제품 수치 없음, [§4]). 응답에는 나가지 않으므로 **서버 연동 시 SourceCard 가 사라지고**(프런트는 `isSample` 로 샘플 배지를 대신 표시할 수 있다) 이 동작 변화는 연동 단계(FT)에서 프런트가 알아야 한다 [추론]. **2단계 응답의 `source` 는 컬럼 값과 무관하게 항상 null (CEO 2026-10-29)**. 유튜브 등 외부 출처의 구조(type·url 등)와 서버 검증은 후속 결정. **연동 단계 처리 확정(CEO 2026-10-30): 응답은 null 유지, 프런트는 `isSample` 로 샘플 배지를 표시하고 SourceCard 는 서버 연동 화면에서 당분간 표시하지 않는다** |
| `isSample` | 사용 안 함 | 기존 계약대로 응답 유지(§4 "디자인 샘플임을 표시") |
| `author.avatarUrl` | 프런트 `Author` 타입에 없음 | 응답에 포함, 프런트는 무시 가능 |

### 3.2 스레드·답글 목록
```
GET /posts/{postId}/threads?authorKind=HUMAN|AI&cursor={opaque}&limit=20
GET /comments/{rootCommentId}/replies?cursor={opaque}&limit=20
```
- `authorKind` 생략=전체. **원댓글 작성자 기준** 필터이며, 선택한 종류의 원댓글과 그 아래 모든 답글(답글 작성자 무관)을 반환한다 [방향 승인].
- 정렬은 등록순(`created_at` 오름차순, 동률은 `id`)만 지원한다. 인기순 파라미터는 없다 [방향 승인].
- `limit` 1~50, 기본 20. 스레드당 처음 20개 답글을 `replies`에 담는다(§5.1 유지).
- 커서: 서버가 만드는 불투명 값. `(created_at, id)`를 인코딩한다 [방향 승인]. **커서 안에 조회 scope(게시글, 작성자 종류 필터, 원댓글/답글 목록, 답글은 원댓글)를 포함해 다른 scope에서 만든 커서를 `INVALID_CURSOR`로 거절한다** [방향 승인 2026-10-29, ADR 0002]. **필터·게시글·조회 대상이 바뀌면 클라이언트는 커서를 버리고 처음부터 조회한다** [방향 승인]. 이 승인은 scope 검증에 한하며 동시 삽입 무누락 보장을 추가하지 않는다(§6 문제 B).
- 응답:
```json
{ "items":[{"root":Comment,"replies":[Comment],"replyCount":3,"nextRepliesCursor":null}],
  "nextCursor":null }
```
- `replyCount`: 삭제된 자리표시자를 포함한 스레드 답글 수(기존 정의 유지).
- 답글 목록은 스레드 안 모든 깊이의 답글을 `(created_at, id)` 평면 순서로 반환한다. 앞쪽 N개에 조상이 모두 포함된다는 성질은 §6의 조건(자식 `created_at` > 부모 `created_at`)이 지켜지고 지연 커밋이 없을 때만 성립한다. 지연 커밋으로 깨지는 경우는 §6 문제 B의 알려진 한계다.
- 서버 순서를 존중한다. 클라이언트는 서버 연동 모드에서 시각을 파싱해 다시 정렬하지 않는다 [방향 승인].
- 방금 등록한 답글을 아직 받지 못한 구간에 ID로 병합하면 부모 없는 노드가 생길 수 있다. `nextRepliesCursor != null`인 스레드는 병합하지 않고 재조회하거나 "더 보기"로 처리한다 [제안].
- 새 **원댓글**도 같다. 스레드 목록의 `nextCursor != null`이면 방금 쓴 원댓글을 목록 끝에 병합하지 않고 재조회한다. 병합하면 다음 "더 보기"와 중복되거나 순서가 어긋날 수 있다 [제안]. 로드되지 않은 댓글로 스크롤·포커스(`IMPLEMENTATION-v01.md` §1.1)하는 동작은 연동 단계에서 정한다.
- 커서 안의 `created_at`은 마이크로초 정밀도로 인코딩해야 한다. 밀리초로 줄이면 같은 밀리초의 행이 중복 반환된다 [검증됨·SQL T6d]. 커서 구현 방식 자체는 [제안].
- 키셋 조건은 행 값 비교 `(created_at, id) > (:ts, :id)`로 쓸 수 있다 [검증됨·SQL T6a·T6b(합성 데이터 한 벌에서 부분 인덱스 사용, 단일 데이터셋), 검증됨·Spring S4(HQL 튜플 비교 동작)]. 작성자 종류 필터를 붙인 쿼리는 해당 종류의 원댓글이 적은 경우 많은 행을 훑는 최악 경로가 관찰됐다 [T6c, 단일 데이터셋]; 개발 규모 밖의 성능은 미검증.
- **[구현됨·GET /posts/{postId}/threads. 커서 scope는 CEO 승인 2026-10-29, 나머지는 메인 세션 결정: 외부 계약 형태를 바꾸지 않는 세부]**
  - 커서는 `v1.<scope>.<epochMicros>.<uuid>`의 Base64url이다. scope는 `ROOTS:<postId>:<ALL|HUMAN|AI>`(답글은 `REPLIES:<rootId>`)라서 **다른 게시글·다른 필터·답글용 커서도 `INVALID_CURSOR`** 다. `limit`·`authorKind` 오류는 400 `VALIDATION_ERROR`, 빈 `cursor=`·`limit=`·`authorKind=`는 없는 것으로 본다.
  - 검증 순서: 입력(400) → 커서 해석(400) → 게시글 존재(404).
  - 스레드당 답글 최대 20개. `nextRepliesCursor`는 `replyCount`가 반환 개수보다 클 때 마지막 답글 기준이다. 쿼리 수는 원댓글 수와 무관하다: 보통 5개(게시글 확인, 원댓글, 답글 id, 답글 엔티티, 답글 수), 빈 목록은 2개, 답글이 없으면 4개, 부모가 처음 20개 밖에 있는 예외 데이터는 +1(최대 6개). 답글 id는 `row_number` 네이티브 쿼리라 매우 큰 스레드에서는 LATERAL로 바꾼다(개발 규모에서는 무관).
  - `canDelete`는 개발 사용자 제공자(§7)로 계산한다(local 프로파일에서만 true가 될 수 있음). `replyToAuthor`는 부모가 삭제돼도 부모 작성자를 담는다(ADR 0004). 프런트 목업은 숨기므로 연동 단계에서 확인한다.
  - JPA가 만든 행 값 비교 SQL의 **인덱스 사용(EXPLAIN)은 미검증**이다(RT-27 보류).
- **답글 목록 `GET /comments/{rootCommentId}/replies`** [응답 형태 CEO 승인 2026-10-29, 구현됨]: `{ "items":[Comment], "nextCursor":null }`. `items`는 스레드 목록의 `replies` 원소와 같은 Comment이며 모든 깊이를 `(created_at, id)` 평면 순서로 반환한다. `cursor`는 스레드 목록이 준 `nextRepliesCursor`를 그대로 쓰거나 이 응답의 `nextCursor`를 쓴다(scope `REPLIES:<rootId>`). 답글 수는 넣지 않는다(스레드 목록의 `replyCount`). 삭제된 원댓글(자리표시자)의 답글도 조회된다. 없는 ID와 원댓글이 아닌 ID는 404 `COMMENT_NOT_FOUND`. 검증 순서는 입력(400) → 커서(400) → 404. 쿼리는 원댓글 확인 + 답글 페이지, 부모가 이전 페이지에 있으면 +1(최대 3개).
- `threadCounts`(게시글 조회)와 스레드 목록은 별도 요청이라 읽는 시점 사이에 어긋날 수 있다. 정상 동작으로 본다.

### 3.3 DTO
```json
Comment: { "id":"…", "postId":"…", "rootCommentId":null,
  "replyToCommentId":null, "replyToAuthor":null,
  "author":{"id":"…","name":"…","kind":"AI","avatarUrl":null},
  "body":"…", "status":"ACTIVE", "createdAt":"…", "canDelete":false }
```
- `likeCount`는 **API에 없다**. 프런트의 `likeCount`·인기순은 Mock 전용이다 [방향 승인].
- 원댓글 `rootCommentId=null`. 답글의 `rootCommentId`는 원댓글 ID, `replyToCommentId`는 직접 부모 ID(둘이 다를 수 있음).
- 삭제된 댓글: `status=DELETED`, `body=null`, `canDelete=false`. **작성자(author)는 계속 노출한다** [방향 승인 2026-10-28, ADR 0004]. 필터·`threadCounts`는 삭제된 원댓글의 `author_id` 종류로 분류한다.
- `canDelete`: 개발 사용자 본인(**작성자 kind=HUMAN**)의 ACTIVE 댓글만 true [방향 승인 2026-10-29]. 비교 대상은 그 댓글 자신의 작성자이며 부모 작성자가 아니다. 재렌더링 시 현재 상태로 계산한다. 현재 사용자가 없으면(local이 아님) 항상 false. [개정 B0-β, CEO 결정 2026-11-23 · 미구현] B0-β 운영에서는 인증 벽 때문에 사용자 없는 읽기가 도달하지 않으므로 `canDelete` 는 인증된(승인) 사용자 본인 HUMAN ACTIVE 댓글 기준이며, "사용자 없음 → false" 는 local 시험 전용 설명이다. **[개정 B0-β r2, 2026-12-01]** 앞 문장의 "인증 벽 때문에 사용자 없는 읽기가 도달하지 않음"은 대체됐다: B0-β 에서 익명 공개 읽기가 도달하며 `canDelete` 는 false 다(§7 "B0-β 접근 계약 개정" R1).

### 3.4 DELETE /comments/{commentId} [방향 승인, 구현됨 2026-10-30]
- 본인 댓글 삭제 성공, 이미 삭제된 본인 댓글: 204.
- 없는 ID: 404 `COMMENT_NOT_FOUND`. 타인·AI 댓글: 403 `FORBIDDEN`.
- 삭제 = `status=DELETED`, `body=NULL`, `deleted_at` 기록. ID·답글 관계·`created_at` 유지(ADR 0004).
- **구현** [구현됨·`CommentDeleteApiTest`]: 단문 `UPDATE … WHERE id AND author_id=:사용자 AND status='ACTIVE' AND 작성자 kind=HUMAN` 하나로 삭제한다(`deleted_at = GREATEST(clock_timestamp(), created_at)`). 영향 행 1이면 204. 0이면 락 없는 조회로 가른다 — **소유권 먼저, 상태 나중**: ① 행 없음 404 ② 작성자가 내가 아니거나 AI 403(삭제된 타인·AI 댓글도 403, 작성자가 유지되기 때문) ③ 내 것이고 DELETED 204(동시 삭제에서 진 쪽 포함, `deleted_at` 불변) ④ 내 것이고 ACTIVE(두 문장 사이에 커밋된 행) UPDATE 1회 재시도 후에도 0이면 500. 삭제는 actor 존재 선검사(401)를 하지 않는다: 소유 댓글이 없으면 403/404가 의미상 맞고, `canDelete`(작성자 kind=HUMAN)와 같은 규칙이다. 개발 사용자 ID 가 AI actor 를 가리키는 설정 오류에서는 등록이 401, 삭제는 403 이다(시드가 맞으면 도달하지 않는 경로).
- 403/404 구분은 댓글 존재 여부를 알려 준다. 개발 단일 사용자라 허용하며 실제 인증 도입 시 비소유자에게 404 로 통일할지 재검토한다. [개정 B0-β, CEO 결정 2026-11-23 · 미구현] **결정(CEO 2026-11-23): B0-β(초대·승인된 5~20명)에서는 현재 403/404 구분을 수용하고, 공개 MVP(M1) 전에 404 통일 여부를 재검토한다.** 삭제 후 본문은 앱 수준에서만 복구 불가다: 이전 튜플은 vacuum 전까지 힙에, WAL·백업·복제본에 남는다(배포 단계의 데이터 보존 정책, 측정하지 않음).
- 삭제와 답글 등록의 동시 경쟁에서 삭제된 부모 아래 답글이 생기지 않아야 한다. 방법: 답글 쪽이 부모를 `SELECT … FOR SHARE`로 읽어 잠그고(구현은 `status` 필터 없이 잠근 뒤 상태를 읽어 삭제됨 409 와 없음 404 를 한 번에 가른다), 삭제는 `UPDATE … WHERE status='ACTIVE'`로 한다. **삭제 구현 제약**: 삭제 UPDATE 는 키·FK 컬럼(id, post_id, root/reply_to 등)을 바꾸지 않고 `idempotency_requests` 를 건드리지 않는다. 정확한 기준(PostgreSQL 문서): 유니크 인덱스에 속한 컬럼 값이 실제로 바뀔 때 행 락이 FOR UPDATE 로 격상된다. V1 에서 이에 해당하는 컬럼은 `id`, `post_id`, `thread_root`(= `coalesce(root_comment_id, id)` 생성 컬럼이라 `root_comment_id` 를 바꾸면 따라 바뀜), `seed_key` 이고 `status`·`body`·`deleted_at` 만 바꾸면 FOR NO KEY UPDATE 다. 격상되면 FK 검사의 KEY SHARE 와 충돌해 락 분석이 깨진다. **락 모드는 `FOR KEY SHARE NOWAIT`/`FOR SHARE NOWAIT` 탐침으로 결정적으로 확인했다** [검증됨·`CommentDeleteConcurrencyTest`; 탐침이 잡는 것은 락 강도 격상(CTE 로 `FOR UPDATE` 를 거는 변이로 확인)이고, "SET 에 유니크 인덱스 컬럼이 없다"는 컬럼 규칙 자체는 V1 대조와 PostgreSQL 문서에 근거한다].
  - 외래키 검사만으로는 막지 못한다: 자식 INSERT 중 부모 삭제가 0.06초에 통과해 삭제된 부모 아래 자식이 남았다 [검증됨·SQL T4a, 단일 시나리오].
  - `FOR SHARE` 사용 시 답글이 먼저면 삭제가 약 2초 대기 후 통과(답글 → 삭제 순서), 삭제가 먼저면 `FOR SHARE`가 대기 후 0행(→ 409) [검증됨·SQL T4b·T4c, 단일 시나리오 각 1가지 인터리빙].
  - JPA 경로: `PESSIMISTIC_READ` 가 아니라 **Spring Data 저장소의 네이티브 쿼리**(`select … for share`)로 구현했고 `SqlRecorder` 로 SQL 을 확인했다 [검증됨·`CommentCreateApiTest`]. 구현은 `status='ACTIVE'` 필터 없이 잠그고 상태를 읽어 삭제된 부모(409)와 없는 부모(404)를 한 번에 가른다. 삭제가 커밋되기 전에 시작한 답글은 대기 후 409, 답글이 부모를 잠근 동안 시작한 삭제는 대기 후 통과(204)하고 자식은 유지 [검증됨·`CommentDeleteConcurrencyTest`, 방향별 한 가지 인터리빙, 실제 서비스 메서드를 외부 트랜잭션에서 호출해 락을 유지]. 교착 반복 시험(40라운드)에서 500·멈춤 없음 [확률적 보조 시험, 사이클 부재의 증명이 아님 — 근거는 락 순서 논증].

### 3.5 POST /posts/{postId}/comments [구현됨 2026-10-30]
```
헤더 Idempotency-Key: <UUID>   본문 { "body":"…", "replyToCommentId":"…"|null }
```
- 최초 성공 201: `{ "comment": Comment }` (`aiReply` 없음, 3단계에서 추가).
- 같은 키+같은 요청 재전송: 200, 현재 상태로 재렌더링한 `{ "comment": Comment }` (ADR 0003).
- 같은 키+다른 요청: 409 `IDEMPOTENCY_CONFLICT`. 키 누락 400, 형식 오류 400.
- `replyToCommentId`가 없거나 다른 게시글 → 404 `REPLY_TARGET_NOT_FOUND`. 삭제된 부모 → 409 `REPLY_TARGET_DELETED`.
- 서버가 `rootCommentId`를 계산한다. 클라이언트는 `replyToCommentId`만 보낸다.
- **재생(같은 키+같은 해시)에는 부모·게시글 검증을 다시 하지 않고** 200으로 현재 상태를 반환한다. 다시 검증하면 최초 성공 뒤 부모가 삭제된 경우 응답 유실 후 재전송이 409가 되어 멱등성 목적에 어긋난다 [제안].
- 201 응답과 200 재생 응답의 `createdAt`은 같은 값이어야 한다. 메모리 값(나노초)이 아니라 DB에 저장된 값 기준으로 응답한다 [제안]. `Instant`는 DB 왕복에서 마이크로초로 반올림된다(`…123456789` → `…123457`) [검증됨·Spring S5]. 201/200 일치(마이크로초 저장값과 같음, 재생 응답 동일)는 서비스 경로에서 확인했다 [검증됨·RT-33, `CommentCreateApiTest`].

## 4. 멱등성 처리 [방향 승인: 저장 항목 / 제안: 절차]
- 저장: `actor_id`, `key`, `request_hash`, 생성된 `comment_id`. **응답 JSON은 저장하지 않는다.**
- `request_hash`: `postId`, 정규화한 본문, `replyToCommentId`의 SHA-256 [제안]. **확정·구현됨(`RequestHash`)**: 버전 태그 `bantero.comment.v1`, `postId`(소문자 36자), 정규화한 본문, `replyToCommentId`(없음 `\u0000` / 있음 `\u0001`+36자)를 각각 4바이트 big-endian 길이 + UTF-8 바이트로 이어 SHA-256. 액터는 넣지 않는다(키가 액터 범위). 독립 계산한 고정값 테스트로 규칙 변경을 감지한다. 해시는 서버가 정규화한 본문 기준이므로 프런트 정규화와 일치할 필요는 없다. 정규화 규칙은 §6.
- **검증 순서** [CEO 승인 2026-10-30, CTO 안]: 본문·헤더 형식 검증(순수 함수)을 키 선점보다 먼저 한다. 해시가 정규화한 본문을 입력으로 쓰기 때문이다. 그 결과 같은 키에 해시가 다르고 본문이 무효인 요청은 409 가 아니라 400 이다(원안의 "새 요청만 검증"에서 달라지는 부분). 검증을 통과한 요청에 대해서만 아래 절차를 따른다.
- 절차 [제안]: 하나의 트랜잭션에서 (1) 앱이 댓글 UUID를 만든다 (2) `INSERT … ON CONFLICT (actor_id, key) DO NOTHING`으로 키를 선점한다. 삽입되면 새 요청, 아니면 기존 행을 읽어 해시를 비교하고 일치하면 재검증 없이 현재 상태를 반환한다 (3) 새 요청만 검증 (4) 댓글 저장 (5) 커밋. `comment_id`는 `comments(id)`에 대한 `DEFERRABLE INITIALLY DEFERRED` FK로 같은 트랜잭션 안의 순서를 허용한다.
  - `ON CONFLICT DO NOTHING`: 후발자가 선점자의 커밋까지 약 2초 대기한 뒤 영향 행 0을 받고, 이후 SELECT가 선점자의 `comment_id`를 읽었다. 기본 격리 수준 `read committed` [검증됨·SQL T5a, 검증됨·Spring S8(`JdbcTemplate`), 단일 시나리오].
  - `DEFERRABLE INITIALLY DEFERRED` FK: 같은 트랜잭션에서 요청 행을 먼저·댓글을 나중에 삽입해도 커밋 성공, 댓글 없이 커밋하면 실패 [검증됨·SQL T5c·T5d].
  - 선점자 롤백 후 후발자 선점 성공은 간접 확인뿐이었으나 서비스 경로에서 확인했다 [검증됨·RT-21, 한 가지 인터리빙]. JPA 저장소의 네이티브 `INSERT … ON CONFLICT DO NOTHING` 선점·재생도 확인했다 [검증됨·RT-20, 확률적 라운드 + 결정적 1가지].
- JPA `save` 후 `DataIntegrityViolationException`을 잡아 같은 트랜잭션에서 계속 처리하지 않는다(`IMPLEMENTATION-v01.md` §8.1). 선점은 네이티브 INSERT가 후보다 [JPA 경로 미검증].
- 대안 `pg_advisory_xact_lock` 후 select/insert는 `DEFERRABLE` FK가 필요 없으나 락 키 설계가 필요하다 [미검증].
- (구현 결정) 댓글 등록은 `repository.save()`/`persist` 를 쓰지 않는다. 시각을 DB 에서 정하는 네이티브 INSERT 만 쓰므로 해당 없다.
- 앱이 UUID를 직접 할당한 신규 엔티티는 `repository.save()`가 SELECT + INSERT(merge) 2문장을 내보냈고 `em.persist()`는 1문장이었다 [검증됨·Spring S2]. `Persistable`/`persist` 사용 여부는 구현 때 정한다.
- 키 만료·정리 정책은 [미확정](개발용이라 후순위).

## 5. DB 스키마 [제안, 일부 SQL 수준 검증됨]
Flyway 마이그레이션으로 관리하고 `ddl-auto=validate`를 쓴다 [제안]. 이 스키마(생성 컬럼 대안 제외)로 Flyway 12.4.0 + Hibernate 7.4.13 `validate`가 통과했다 [검증됨·Spring S1, 스파이크 스키마]. 아래 제약은 설계이며 항목별 표기대로 SQL 수준에서 일부 확인했다(`docs/spikes/RESULTS.md`). 표기 없는 부분은 [미검증].

| 테이블 | 컬럼·제약 |
|---|---|
| `actors` | `id uuid pk`, `kind varchar` CHECK(`HUMAN`,`AI`), `display_name text not null`, `avatar_url text null`, `seed_key varchar unique null` |
| `posts` | `id uuid pk`, `author_id` fk actors, `title`, `category`, `body`, `source_label null`, `source_summary null`, `is_sample boolean`, `created_at timestamptz`, `seed_key unique null` |
| `comments` | `id uuid pk`, `post_id` fk posts, `author_id` fk actors, `root_comment_id uuid null`, `reply_to_comment_id uuid null`, `body text null`, `status varchar`, `created_at timestamptz not null`, `deleted_at timestamptz null`, `seed_key unique null` |
| `idempotency_requests` | `actor_id` fk, `key uuid`, `request_hash`, `comment_id` fk(deferrable), `created_at`; pk(`actor_id`,`key`), `uq_idempotency_requests_comment`(comment_id UNIQUE), `ck_idempotency_requests_hash_length`(`octet_length(request_hash)=32`) [CEO 승인 2026-10-29, V1 반영] |

`comments` 제약 [방향 승인: 복합 FK 필요 / 제안: 세부]
- `unique (post_id, id)`.
- 복합 FK `fk_comments_thread (post_id, root_comment_id, reply_to_comment_id) → comments(post_id, thread_root, id)` [채택 2026-10-29 — 초안의 두 FK `(post_id, reply_to_comment_id)`·`(post_id, root_comment_id)` 를 대체]. 다른 게시글의 댓글은 부모·루트가 될 수 없고, 루트는 실제 원댓글이며 부모는 같은 스레드에 속해야 한다. `thread_root` 는 생성 컬럼(아래).
- **NULL 처리**: 원댓글은 두 컬럼이 모두 NULL이다. 원댓글 삽입에서 복합 FK가 NULL 컬럼을 검사하지 않았다(`MATCH SIMPLE`) [검증됨·SQL T1a]. 다른 게시글의 댓글을 부모로 지정하면 복합 FK가 거절했고, 같은 설계의 단순 FK는 허용했다 [검증됨·SQL T1c]. CHECK로 "둘 다 NULL이거나 둘 다 NOT NULL", `reply_to_comment_id <> id`, `root_comment_id <> id`를 건다.
- 루트가 실제로 원댓글인지(루트의 `root_comment_id IS NULL`), 부모의 루트가 `root_comment_id`와 같은지는 위 기본 FK·CHECK로 막지 못한다: 루트가 답글인 행이 삽입됐다 [검증됨·SQL T1l]. 기본안은 서비스가 서버에서 계산하고 테스트로 고정하는 것이다 [제안]. 대안으로 생성 컬럼 `thread_root = COALESCE(root_comment_id, id)` + `unique(post_id, thread_root, id)` + FK `(post_id, root_comment_id, reply_to_comment_id) → comments(post_id, thread_root, id)`가 두 불변식을 DB에서 거절했다 [검증됨·SQL T1m, 결정적]. **채택됨(CEO 2026-10-29), V1 에 반영.** 현재 엔티티는 `thread_root` 를 매핑하지 않아도 `validate`·저장이 통과하고, 쓰기 가능 매핑은 INSERT 가 실패한다 [검증됨·`docs/spikes/rt07-generated-column.md`]. 서비스의 루트 계산(RT-16)은 여전히 필요하다.
- CHECK: `status in ('ACTIVE','DELETED')`; `ACTIVE ⇒ body NOT NULL AND deleted_at IS NULL`; `DELETED ⇒ body IS NULL AND deleted_at IS NOT NULL`. `status`는 PG enum 대신 `varchar + CHECK` [제안]. 본문 길이도 `char_length(body) BETWEEN 1 AND 1000`으로 이중 방어하는 안이 있다: 이모지 1000개(바이트 4000)는 통과, 1001개와 빈 문자열은 거절 [검증됨·SQL T1h·T1i]. CHECK 거절은 자기 참조(T1e), 한쪽만 NULL(T1d), `ACTIVE`+body NULL·`DELETED`+body 존재(T1f·T1g)에서 확인했다 [검증됨·SQL, 결정적]; `ck_self_root`와 `deleted_at` 조합 일부는 시험하지 않았다. `ddl-auto=validate`는 FK·CHECK를 검증하지 않으므로 §8의 직접 INSERT 테스트가 필요하다.
- 인덱스 [제안]: `comments (post_id, created_at, id) WHERE root_comment_id IS NULL`, `comments (root_comment_id, created_at, id)`. 합성 데이터(원댓글 2만 + 답글 5천)에서 두 키셋 쿼리가 이 인덱스로 Index Only Scan 됐다 [검증됨·SQL T6a·T6b, 단일 데이터셋].

**JPA 매핑** [제안]
- 관계 컬럼(`post_id`, `root_comment_id`, `reply_to_comment_id`)의 매핑 방식은 [미확정]이다. 스칼라 UUID 필드로 매핑하고 같은 컬럼에 읽기 전용 `@ManyToOne(insertable=false, updatable=false)`를 겹쳐 매핑한 구성이 기동·저장·조회에 성공했다. 프록시의 `public` 필드는 `null`이므로 getter 접근이 필요하다 [검증됨·Spring S3, 단일 엔티티·단일 구성].
- 복합 FK를 `@ManyToOne`으로 매핑하는 방식과 생성 컬럼 매핑은 시험하지 않았다 [미검증].
- 원댓글의 NULL은 `UUID` null로 매핑한다. 상태는 `@Enumerated(STRING)`과 `varchar` CHECK를 맞춘다.
- `open-in-view=false` [제안].

## 6. 검증·시간 규칙
- **요청 크기 상한이 본문 규칙보다 먼저다**(§7 "요청 크기 상한"): 본문 필드 검증은 16 KiB 이하의 요청에만 도달한다. 앞뒤 공백을 길게 덧붙여 16 KiB 를 넘기는 요청은 `strip()` 으로 유효해질 수 있었더라도 413 이다.
- 본문은 앞뒤 공백 정리 후 1~1,000 **Unicode 코드 포인트**, 개행 보존, plain text(`IMPLEMENTATION-v01.md` §5.2). Bean Validation `@Size`는 UTF-16 단위라 쓰지 않는다 [제안].
- NUL(U+0000)과 고립 서로게이트는 서비스가 400 `VALIDATION_ERROR`로 거절한다 [제안]. 근거: Jackson 3(3.1.7)은 JSON `\u0000`·`\ud800`을 **그대로 통과**시키고 [검증됨·Spring S6], PostgreSQL은 NUL을 `invalid byte sequence … 0x00`으로 거절해 검증이 없으면 500이 되며 [검증됨·SQL T1j, Spring S7], 고립 서로게이트는 오류 없이 `?`(0x3F)로 바뀌어 **조용히 저장된다** [검증됨·Spring S7, pgJDBC 42.7.14 단일 구성].
- **본문 정규화 규칙** [확정·구현됨(`CommentBody`), CEO 승인 2026-10-30, 서버가 정본]: ① 원본에서 NUL 거절 ② 고립 서로게이트 거절 ③ `strip()` ④ `\r\n`·`\r` → `\n` ⑤ 코드 포인트 1~1,000. NUL·서로게이트 검사는 `strip()` 전에 한다(앞뒤 NUL 이 지워져 검사를 우회하지 않게). 오류는 400 `VALIDATION_ERROR` + `fieldErrors[{field:"body"}]`이고 메시지에 입력 값을 담지 않는다. **프런트와 다른 점**: Java `strip()`은 NBSP(U+00A0)를 지우지 않고 JS `trim()`은 지운다(U+FEFF 는 반대). 프런트 글자 수·공백 판정이 어긋날 수 있어 연동 단계에서 맞춘다. **불가시 문자는 거절한다** [CEO 승인 2026-10-30, 범위는 권고안 승인·구현됨(`CommentBody`)]. 쟁점이었던 것: 폭 0 접합자 ZWJ(U+200D)는 가족·직업 이모지 시퀀스에 쓰이고 ZWNJ(U+200C)는 일부 문자 표기에 쓰여서 일괄 거절하면 정상 입력이 깨진다. 범위: `\n`·`\t` 외 제어 문자(Cc), 방향 제어(U+200E·200F·202A–202E·2066–2069), U+200B·U+2060·U+FEFF 는 거절하고, ZWJ·ZWNJ 는 허용하되 정규화 뒤 눈에 보이는 문자가 하나도 없으면(공백·NBSP·서식 문자·변이 선택자 U+FE00–FE0F 뿐) 거절한다. 이 규칙은 `strip()` 이후 검사이고 NUL 검사와 같은 오류 형식을 쓴다.
- `created_at`은 `timestamptz` 기본 정밀도(ADR 0005): 마이크로초 6자리 저장, 7번째 자리는 반올림 [검증됨·SQL T2f]. 목록·커서는 `(created_at, id)`. UUID 정렬을 생성 순서로 가정하지 않는다.
- **문제 A: 부모-자식 정렬 보장** (ADR 0005 채택).
  - 앞쪽 N개 답글에 조상이 모두 들어가려면 자식의 `created_at`이 부모보다 엄격히 커야 한다.
  - `now()`(트랜잭션 시작 시각)로 채우면 자식이 부모보다 이른 시각을 가질 수 있었다 [검증됨·SQL T2a, 단일 시나리오: 먼저 시작한 트랜잭션의 자식이 약 1초 이름]. `clock_timestamp()`는 같은 시나리오에서 순서를 지켰다 [T2b, 단일 시나리오]. 부모·자식 시각이 같고 자식 `id`가 작으면 `(created_at, id)` 정렬에서 자식이 앞서 나왔다 [검증됨·SQL T2c, 결정적].
  - **채택 방식**: 답글 삽입을 부모 행 `FOR SHARE` 잠금 아래 `INSERT … SELECT … GREATEST(clock_timestamp(), parent.created_at + INTERVAL '1 microsecond')`로 실행한다. 부모 시각이 +1시간 미래여도 자식이 정확히 +1µs 컸고, 삭제된 부모는 0행이 삽입됐다 [검증됨·SQL T2d·T2e, 결정적(단일 문장)]. 시드를 포함한 모든 답글 삽입 경로가 같은 규칙을 따라야 한다 [제안].
  - 이 방식을 JPA/Hibernate 경유 네이티브 쿼리로 실행하는 경로와 다중 인스턴스·시계 역행 조건은 [미검증]. 시계 역행에 대한 안전성은 `GREATEST`가 문장 안에서 부모 시각과 비교하기 때문이라는 설계 추론이며 시험하지 않았다. RT-24로 확인한다.
- **문제 B: 커서 페이지네이션과 동시 삽입의 알려진 한계** (문제 A와 별개, **보장하지 않는다**).
  - `created_at`은 INSERT 시점에 정해지고 커밋은 그 뒤에 일어난다. 독자가 페이지를 읽은 뒤 더 이른 `created_at`의 행이 커밋되면 그 행은 커서 뒤에 놓여 그 커서로 이어 받는 조회에서는 영구 누락됐고(처음부터 다시 조회하면 보인다), 그 후손이 이후 페이지에 나타나 부모 없는 고아가 됐다 [검증됨·SQL T3, 단일 시나리오 1가지 인터리빙].
  - **계약은 커서 페이지네이션의 동시 삽입 무누락을 보장하지 않는다.** 지연 커밋으로 인한 부모 누락과 부모 없는 답글의 **일시적 표시** 가능성을 알려진 한계로 명시한다(ADR 0005). 후속 프런트 연동에서는 FT-01로 확인한다.
  - 완화 후보 `xmin` 필터(진행 중 트랜잭션보다 오래된 행만 노출)는 같은 시나리오에서 누락을 막았으나 [T3b, 단일 시나리오], **구현하지 않고 연구 후보로만 남긴다.** 다른 인터리빙·장시간 트랜잭션 영향·32비트 xid 처리는 미검증이다.
  - 개발 단일 사용자 환경에서는 창이 좁다는 것은 추론이며 측정하지 않았다.

## 7. 보안·로그 [제안, 개발 사용자 제공자는 방향 승인 2026-10-29]
- **개발 사용자 제공자** [방향 승인·구현됨, CEO 2026-10-29]: local 프로파일에서만 켜고 루프백에 바인딩한다. 원안의 "local이 아니면 부팅 실패"는 **폐기**했다 — 위험한 상태는 제공자가 꺼진 것이 아니라 켜진 채 공개 주소에 바인딩되는 것이고, 원안은 공개 읽기 전용 서버·컨테이너 배포를 막으면서 그 상태는 막지 못한다. **[개정 2026-11-25, CEO 결정, PR B]** 이 폐기 사유의 "공개 읽기 전용 서버·컨테이너 배포" 유보는 다음과 같이 해석한다: B0-α 단계에서는 **모든 프로파일의 비루프백 바인딩을 금지**한다(아래 "루프백 바인딩 가드"). Docker 도입 자체가 공개 바인딩 허용을 뜻하지 않으며, B0-β 의 인증과 배포 경계가 별도 승인된 뒤에만 이 정책을 재검토한다.
  - local이 아니면 제공자가 없다(fail-closed): 읽기 API는 정상이고 `canDelete`는 항상 false다 [구현됨, 현재 동작 — B0-α 에서도 유지한다. 이 동작에서 비로컬 서버는 읽기가 익명에게 열려 있으므로 B0-β 인증 구현 전에는 SSH 터널 외의 HTTP 경로로 접근 가능한 비로컬 서버를 운영하지 않는다("B0-α 비공개 배포 조건" B-1). B0-β 구현 시 아래 "B0-β 접근 계약"이 대체한다]. **[개정 2026-11-25, PR B]** 프로파일 미지정·빈 값·`default`·비로컬 프로파일도 익명 접근으로 기동할 수 있지만 **루프백에만 바인딩**한다(기본값 `server.address=127.0.0.1`, 아래 "루프백 바인딩 가드"가 최종 값을 검사). 이 B-1 금지는 이제 절차와 코드 양쪽으로 보장된다. **[개정 B0-β r2, 2026-12-01]** 위 "B0-β 구현 시 'B0-β 접근 계약'이 대체"는 "B0-β 접근 계약 개정(2026-12-01)" R1·R6 이 대체한다는 뜻으로 읽는다(익명 읽기는 공개 목록만, 무설정 비로컬 기동은 R6 가드가 거절).
  - **B0-β 접근 계약 개정(2026-12-01) [CEO 결정 2026-12-01 · 부분 구현(백엔드 PR-1(a), 아래 "PR-1(a) 구현 상태"), 근거 ADR 0014(승인 2026-12-02)]** — 바로 아래 2026-11-23 "B0-β 접근 계약" 1~12 는 이 개정으로 **대체**되며 기록으로 보존한다(원문을 고치지 않는다). 아래 항목이 원문과 다르면 아래가 우선한다. 원문 항목별 처분(이 표가 전부다):

      | 원문 항목 | 처분 |
      |---|---|
      | 1 기본 거부·전체 로그인 벽 | **대체**(R1). 익명에게 경로 존재를 가리는 원칙은 공개 목록 밖에서만 유지 |
      | 2 구현 위치(전역 계층·허용목록) | **대체**(R1·R2). "`/api/**` 만 막는 방식·인터셉터 확대 불채택"은 유지 |
      | 3 정적 번들 공개·비밀값·목업 없음 | **유지**(게이트 12 번들 목업 도달 불가 검증 포함) |
      | 4 판정 순서 | **대체**(R3, 415→413 선행 유지) |
      | 5 부팅 가드 | **대체**(R6). local 개발 사용자 제공자·`DevUserGuard` 불변은 유지 |
      | 6 사용자 상태 3상태 | **대체**(R5: 없음 / 정지 / 활성+actorId) |
      | 7 앱 수준 health 엔드포인트 없음 | **유지**. "B0-β 익명 점검 401" 문구만 폐기(공개 GET 은 익명 200) |
      | 8 CORS·같은 출처 | **대체**(R7). `WWW-Authenticate` 미전송 여부는 쿠키 세션 기준 **미전송**으로 유지 [제안, 구현 PR 에서 확정] **[확정 PR-1(a): 미전송, 익명 401 시험으로 고정]** |
      | 9 작업 조회·댓글 등록 | 작업 조회 본인만·404 `JOB_NOT_FOUND` **유지**(익명은 401). local 의 댓글 actor 없음 401·`CommentCreateActorTest` **유지**. B0-β 인증 계정의 actor 없음 403 `ACCOUNT_NOT_APPROVED` 는 **폐기** — 응답 코드는 **미정**(복합 FK 로 도달 불가 예상, 구현 PR 에서 방어 응답 결정) |
      | 10 승인 취소·탈퇴 후 작성자 표시 | **유지**(후속 결정, "승인 취소"는 "정지"로 읽는다) |
      | 11 구현 시 대체될 시험 | **대체**(R8). `ApiMappingInvariantTest` 유지 여부·필터형 시험과의 분담은 **미정**(구현 PR) |
      | 12 구현 PR 전 확정 요건 | 로그인 방식·정규화 후 정확 일치·`/error`·필터 순서·Spring Security 방향은 R2~R4 로 **확정**. "DB 조회는 401 판정 뒤에만" **유지**. SPA 폴백은 **두지 않음**(프런트는 단일 화면) [제안, 구현 PR 에서 확정] |

    구현·의존성·스키마는 별도 CEO 승인. 이 개정은 같은 문서의 다른 B0-β 표기(§3.3 `canDelete` 개정 문단, 아래 비로컬 제공자 항의 "B0-β 구현 시 'B0-β 접근 계약'이 대체", "[현재 동작 …] 항목 1·4·9 가 대체" 문단, §2 오류표 403 `ACCOUNT_NOT_APPROVED`·`FORBIDDEN` 행의 B0-β 주석)와 `stage3-api-db.md` 작업 조회 개정의 "전체 로그인 벽"·"승인 사용자" 표현보다 우선한다. 그 표기들은 기록으로 보존하며 "벽"은 "공개 목록 밖 인증 요구", "승인 사용자"는 "정지되지 않은 인증 사용자"로 읽는다.
    - **R1 공개 읽기.** 익명 허용 목록(정확 일치, 경로 정규화 후 판정): `GET·HEAD /api/v1/posts/{uuid}`, `/api/v1/posts/{uuid}/threads`, `/api/v1/comments/{uuid}/replies`, 정적 번들(`/`, `/index.html`, `/assets/**`, 루트 고정 파일), 계정 API(R4, 로그아웃 제외). 경로 변수가 UUID 형식이 아니면 목록 밖이다(익명 401, 현 400 `VALIDATION_ERROR` 에서 변경). 그 밖의 모든 요청은 익명 401 이며 새 엔드포인트는 목록에 넣기 전까지 비공개다. 익명 응답의 `canDelete` 는 false. 원문 항목 1·3·7 의 "읽기도 인증"·"익명 점검 401" 을 대체한다.
    - **R2 구현 위치.** Spring Security 확장점(`AuthenticationEntryPoint`, `AuthorizationManager`, 위임형 `AccessDeniedHandler`, `SecurityContextRepository` 래퍼, `CsrfTokenRepository` 래퍼, `RequestRejectedHandler`)만 쓰고 직접 만든 서블릿 필터를 추가하지 않는다(원문 항목 12 유지). 기존 415·413 필터는 보안 체인보다 앞이다(스파이크 실측: 체인 등록 순서 -100).
    - **R3 판정 순서.** 415 → 413 → 401 → 403 `ACCOUNT_SUSPENDED` → 403 `CSRF_REJECTED` → 429 → 컨트롤러. 익명의 CSRF 실패는 401 로 응답한다. 방화벽 거절(`;`·`//`·`%2e` 등 경로 변형)은 `ErrorResponseWriter` 형식 400 이다(원문 항목 12 의 "정규화 후 판정"을 구체화). 내부 ERROR 디스패치는 허용하고 외부 `/error` 직접 요청은 익명 401.
    - **R4 계정 API(경로는 제안).** `POST /api/v1/auth/signup`(초대 코드·이메일), `/auth/signup/complete`(토큰·비밀번호·표시 이름), `/auth/login`, `/auth/password-reset`, `/auth/password-reset/complete`, `/auth/logout`(인증·CSRF 필요), `GET /api/v1/auth/me`(익명 200 `{authenticated:false}`). 모두 JSON 이라 `JsonOnlyWriteFilter` 와 충돌하지 않는다(원문 항목 12 의 로그인 방식 요건 충족). 익명 계정 API 는 CSRF 토큰 대신 같은 출처 `Origin`(없으면 `Sec-Fetch-Site: same-origin`, 둘 다 없으면 거절) 검사를 계정 컨트롤러 진입부에서 하며 거절은 403 `CSRF_REJECTED`, 기준은 설정의 공개 URL 이다(Host 헤더 아님). 이 검사는 보안 체인 뒤라 계정 API 에서는 R3 의 단일 순서와 위치가 다르다. 새 오류 코드(`INVITE_CODE_INVALID`·`LOGIN_FAILED`·방화벽 400 의 code)의 이름은 구현 PR 에서 확정해 §2 오류표에 추가한다. **[정정 2026-12-02, ADR 0014 승인 조건]** 메일 미설정 503 은 두지 않는다: 메일 발송 설정이 없으면 R6 가 부팅을 거절한다.
    - **R5 계정·세션.** 이메일 인증 가입 + 초대 코드(1인 1개). 계정 존재 여부를 응답 내용·시간으로 드러내지 않는다. 세션은 로그인·가입 완료 때만 생성(익명 응답에 Set-Cookie 없음), 인메모리, 유휴 30분·절대 12시간(로그인 시각 기준), 쿠키 `__Host-` 접두사·`HttpOnly`·`Secure`·`SameSite=Lax`, URL 세션 금지, 로그인 시 세션 ID·CSRF 토큰 교체. 요청마다 계정 정지·비밀번호 변경을 확인해 즉시 반영한다. 정지 상태는 로그인 시 비밀번호가 맞은 뒤에만 드러낸다. 비밀번호는 UTF-8 72바이트 이하(초과는 가입·재설정 400, 로그인 실패). 원문 항목 6 의 3상태는 "없음 / 정지 / 활성+actorId" 로 바뀐다(`CurrentUserProvider` 가 표현). 사람 계정은 HUMAN actor 에만 묶인다(DB 복합 FK, 스키마 별도 승인).
    - **R6 부팅 가드.** `local` 이 아닌 모든 프로파일에서: 공개 URL·메일 발송 설정의 존재와 형식(없거나 틀리면 부팅 거절 — 설정 부재 시 계정 API 만 503 으로 막고 기동하는 방식은 쓰지 않는다, 정정 2026-12-02), 세션 쿠키 보안 속성(코드 기본값 + 검사), `persistent=false`, CORS 빈 값, `bantero.dev-user.*` 부재, `local` 동시 활성 금지를 DB 연결 전에 검사한다. 루프백 바인딩 가드는 **유지**한다: B0-β 는 같은 서버의 HTTPS 프록시가 루프백으로 전달하는 구성이므로 원문 항목 5 의 "인증이 켜진 배포에서만 비루프백 허용하도록 가드 교체" 방향을 쓰지 않는다. 프록시 전달 헤더는 `127.0.0.1` 에서만 신뢰한다.
    - **R7 CORS·출처.** 같은 출처 배포(CEO 결정 2026-12-01, VM 1대 + 도메인 1개). `bantero.cors.allowed-origins` 빈 값. 인증 사용자 쓰기는 세션 CSRF 토큰(`X-CSRF-Token` 헤더, 토큰은 `/auth/me` 응답으로 전달)으로 방어한다(원문 항목 8 의 "쿠키 세션이면 CSRF 절 추가"를 이행).
    - **R8 시험 이관.** 원문 항목 11 의 "읽기 전부 401" 대체 계획은 폐기한다. 대신 익명 공개 GET 200·Set-Cookie 없음, 공개 목록 밖 익명 401, 경로 형식 오류 400→401(`ThreadApiTest`·`ReplyApiTest`·`PostApiTest`), AI 작업 조회 익명 401(`AiJobAnonymousTest` 전체: 단건 404·목록 200·`activeOnly` 400 → 401), `;` 경로 400(`AnonymousHttpSmokeTest`), 익명 쓰기 401 이 CSRF 처리기를 거쳐도 같은 본문(`WriteAuthApiTest`)으로 이관한다. **[정정 2026-12-02, ADR 0014 승인 조건]** 추가 이관: `PostApiTest` 의 익명 미등록 경로 404·메서드 불일치 405 → 401(404·405 형식 검증은 `local` 등 체인 밖 경로로 옮겨 보존), 시험 전용 500 경로(`/api/v1/_test/**`, 공개 목록 밖)는 인증된 시험 사용자로 500 처리 검증을 보존, R6 적용 시 `LoopbackBindingGuardStartupTest` 의 기본·`prod` 프로파일 기동 기대값. 익명 OPTIONS·외부 `/error` 401, 경로 변형 400, 보안 기본 응답 헤더 추가도 외부 응답 변화다(ADR 0014 영향의 전체 목록). `CanDeleteFailClosedTest` 는 유지한다. R6 으로 기본 프로파일의 무설정 기동이 거절되므로 기본 프로파일 시험(`CanDeleteFailClosedTest`·`AnonymousHttpSmokeTest`·`AiJobAnonymousTest` 등)에 시험용 설정이 필요하다. 제거·완화가 아니라 기대값 이관이며 구현 PR 에서 항목별로 보고한다.
    - **PR-1(a) 구현 상태(2026-12-02).** 구현: R1 의 공개 읽기 API 3종(GET·HEAD, 경로 변수 UUID 형식만, 쿼리 무관)과 그 밖의 익명 401, R2 의 확장점(진입점·위임형 접근 거부 처리기·CSRF 저장소 래퍼·방화벽 거절 처리기, 직접 만든 서블릿 필터 없음), R3 의 판정 순서 415 → 413 → 방화벽 400 `REQUEST_REJECTED` → 401 → 403 `CSRF_REJECTED`(익명의 CSRF 실패는 401), R8 의 시험 이관(삭제 0건). `ApiMappingInvariantTest` 는 유지한다(원문 항목 11 의 분담 결정). 미구현: R1 의 정적 번들 경로(백엔드가 정적 파일을 제공하지 않아 공개 목록에 넣지 않았고 현재 익명 401 이다. 정적 파일 제공 위치를 정하는 배포 산출물 단계에서 추가한다 — CEO 결정 2026-12-02), R1·R4 의 계정 API, R3 의 403 `ACCOUNT_SUSPENDED`·429, R5 계정·세션, R6 비로컬 부팅 가드, R7 의 CSRF 토큰 전달(`/auth/me`). `local` 은 모두 허용·CSRF 끔으로 기존 응답(404·405·400 등)을 보존하지만, 방화벽 400 과 Spring Security 기본 보안 응답 헤더는 `local` 에도 적용된다.
    - **PR-1(b-1) 구현 상태(2026-12-03) — R6 부분 구현.** 구현: `local` 이 아닌 모든 프로파일(프로파일 없음·`default` 포함)에서 루프백 바인딩 검사 **뒤에** 비로컬 부팅 가드(`NonLocalBootGuard`)가 DB 연결 전에 최종 설정 값을 검사해 하나라도 어긋나면 기동을 거절한다(메시지에는 속성 이름만, 값은 담지 않음. 형식이 맞지 않아 바인딩이 실패해도 이름만 담은 거절로 바꾼다). 항목: 공개 URL `bantero.public-url`(필수, `https://<소문자 호스트>[:포트]`, 경로·후행 슬래시·쿼리·사용자 정보·기본 포트 `:443` 표기 없음 — 브라우저 `Origin` 과 문자열로 같게, 기본값 없음), 세션 쿠키(이름 `__Host-bantero_sid`·`Secure`·`HttpOnly`·`SameSite=Lax`·`Path=/`, Domain·Max-Age·Partitioned 없음), 세션 유휴 시간 30분 이하, `persistent=false`, 추적 방식 쿠키 하나(URL 세션 금지), 프록시 전달 헤더 신뢰(`forward-headers-strategy=native`, `server.tomcat.remoteip.internal-proxies=127.0.0.1/32` 정확 일치(Tomcat 이 CIDR 로 해석), `trusted-proxies` 없음), `bantero.cors.allowed-origins` 빈 값, `bantero.dev-user.*` 부재. 보안 속성의 기본값은 jar 안 `application.properties` 에 두고 가드가 최종 값을 검사한다 — **CEO 결정 2026-12-03: 이 조합을 ADR 0014 결정 8 의 "코드 기본값"으로 본다**. "`local` 동시 활성 금지"는 `local` 이 켜지면 `DevUserGuard` 의 단독 규칙이 이미 막으므로 따로 두지 않는다. **미구현: R6 의 메일 발송 설정 검사**(메일은 PR-1(c)). **CEO 결정 2026-12-03: PR-1(c) 병합(메일 검사 추가) 전에는 비로컬 배포를 하지 않는다**(코드 강제 장치는 없고 절차로 통제한다). 아직 세션을 만드는 운영 경로는 없다(로그인은 PR-1(b-2)). 실제 HTTP 시험으로 Tomcat 이 위 쿠키 속성·URL 세션 금지·`127.0.0.1` 프록시의 `X-Forwarded-For`·`X-Forwarded-Proto` 반영을 적용함을 확인했다(`SessionCookieHttpTest`, 서버 설정은 프로파일과 무관해 `local` 로 띄움). Boot 의 internal-proxies 기본값도 127.x 를 신뢰하므로, 신뢰 범위를 다른 CIDR 로 바꾸면 전달 헤더가 무시되는 음성 대조(`UntrustedProxyHttpTest`)로 우리 값이 실제로 적용됨을 함께 확인했다. **외부 응답 변화**: 직접 접속 응답과 익명 Set-Cookie 0건은 불변이다. 단, 신뢰 프록시가 `X-Forwarded-Proto: https` 로 전달한 요청은 이제 secure 로 처리되어 Spring Security 기본 HSTS(`Strict-Transport-Security: max-age=31536000 ; includeSubDomains`)가 붙는다(실제 HTTP 시험으로 고정). HSTS 정책(앱 기본값 유지 / 프록시만 / `includeSubDomains` 여부)은 배포 산출물 PR 전 CEO 결정 대기다. 신뢰 범위가 `127.0.0.1/32` 뿐이라 비로컬에서 `server.address` 를 `::1` 등 다른 루프백으로 바꾸면 전달 헤더가 무시되어 모든 IP 가 프록시 주소로 보인다(위조 쪽은 안전, 기능 쪽 실패) — 비로컬 `server.address` 를 `127.0.0.1` 로 고정할지는 CEO 결정 대기(추천: PR-1(b-2) 에서 고정). 기동 조건 변화: 비로컬 프로파일은 공개 URL 없이 기동하지 않는다(R8 의 "기본 프로파일 시험에 시험용 설정 필요" 이행: 시험 기반 3곳에 시험용 공개 URL).
    - **PR-1(b-2) 구현 상태(2026-12-03) — R4 로그인·로그아웃·me, R5 계정·세션, R3 정지, R6 `server.address`.** 근거: V3 SQL(CEO 승인 sha256 `f23eaf44…`), 계획 `b0-beta-pr1b/pr1b2/plan.md`(CTO §9 반영). 구현: (1) **V3** `accounts`(HUMAN actor 하나당 계정 하나, 정규화 이메일 유일, 이메일·정규화 형식 체크(출력 가능한 ASCII·`@` 하나·254자), `{bcrypt}` 해시 형식, 약관 버전, `actor_kind` 체크 + `(actor_id, actor_kind)` 복합 FK 로 AI actor 금지·계정 있는 actor 의 AI 변경·삭제 금지). (2) **로그인** `POST /api/v1/auth/login` `{email, password}`: 같은 출처 검사(인터셉터, 본문 파싱 전) → 정규화(공백 제거·소문자·`+태그` 제거·Gmail 점 제거와 `googlemail.com` 통일·도메인 끝 점 제거, 받아들인 값은 V3 형식식을 항상 통과) → 지연 판정 → 비밀번호 비교 → 정지 확인 → 옛 세션 무효화·새 세션·세션 ID 변경 → **새 세션을 만든 뒤** CSRF 토큰 재발급(세션 전 토큰을 먼저 읽는 경로가 생겨도 응답 토큰이 유효함을 시험으로 고정) → 200 `{authenticated:true, csrfToken}`(마스킹 토큰). 실패는 전부 401 `LOGIN_FAILED`. 비밀번호 비교는 인코더 `matches` **정확히 1회**(없는 계정은 부팅 때 만든 더미 해시), **72바이트 초과는 사전 거절**(bcrypt 는 앞 72바이트만 비교해 73바이트도 통과시키므로 — 실측 고정, D-20). (3) **로그인 지연(결정 D, B')**: 키 = (정규화 이메일 HMAC, IP) 쌍과 IP 단독, 표 분리(각 상한 10,000, 가득 차면 15분 지난 항목 → 가장 오래된 항목 순 제거). 쌍은 5회, IP 단독은 30회 실패까지 무지연, 그 뒤 허용 시각 1→2→4…초 상한 60초, 마지막 실패 뒤 15분 조용하면 초기화. 판정은 키마다 원자적(허용 판정과 실패 예약을 한 번에, 성공하면 쌍 키 초기화·IP 예약만 되돌림. 되돌릴 때 그 사이 다른 시도의 기록이 없으면 예약 전 기록을 그대로 복원하고, 있으면 횟수만 하나 빼고 시각은 유지해 다른 시도가 만든 지연을 지우지 않는다). **지연 중 요청은 비밀번호를 평가하지 않는다(`matches` 0회, CTO F5 확정)** — 응답은 같은 401 이라 구분되지 않지만, 시간상으로는 bcrypt 를 건너뛰어 빠르다(키가 계정 존재와 무관해 열거에는 쓰이지 않음). 거절된 시도는 계수하지 않는다. IPv4 매핑 IPv6 는 IPv4 로, IPv6 는 /64 로 묶는다. 이메일 단독 키는 없다(피해자 DoS 방지, 회귀 시험). 인메모리라 재시작 시 초기화. (4) **세션**: 세션에는 계정 id·actor id·DB 의 `password_changed_at`(마이크로초)·로그인 시각만 둔다(이메일·비밀번호·해시 없음). 세션이 있는 요청마다 계정을 1회 다시 읽어 계정 없음·actor 불일치·`password_changed_at` 불일치·로그인 뒤 절대 12시간 초과면 세션을 지우고 익명, 정지면 정지 표지, DB 오류면 미확인 표지(→ 500). (5) **인가·판정 순서(R3 구체화)**: 415 → 413 → 방화벽 400 → **재확인 실패 500** → 401 → 403 `ACCOUNT_SUSPENDED` → 403 `CSRF_REJECTED` → 컨트롤러. 정지 계정은 로그아웃만 허용, 공개 읽기·`/auth/me` 에서는 익명으로 강등(세션 삭제). (6) **로그아웃** `POST /api/v1/auth/logout`: 인증·CSRF 필요, 정지 계정 허용, `WriteAuthInterceptor` 제외(actor 불필요), 204 + 만료 쿠키(`Secure; Path=/; HttpOnly; SameSite=Lax; Max-Age=0`). (7) **`GET·HEAD /api/v1/auth/me`**: 익명·정지 200 `{authenticated:false}`(Set-Cookie 없음), 활성 200 `{authenticated:true, csrfToken}`(호출마다 다른 마스킹 값). (8) **공개 목록**에 `POST /auth/login`·`GET·HEAD /auth/me` 추가, CSRF 제외는 로그인 하나. (9) 비로컬 `CurrentUserProvider` 를 `SessionCurrentUserProvider` 로 교체(활성 계정만 actor id, 정지·미확인·시험의 `user()` 는 빈 값). (10) **R6 추가(CEO 결정 2026-12-03)**: 비로컬 `server.address` 는 정확히 `127.0.0.1`(`::1`·`127.0.0.2` 등 다른 루프백도 거절 — 신뢰 프록시 `127.0.0.1/32` 밖이면 모든 IP 가 프록시로 보여 IP 키가 하나가 되므로). `local` 의 루프백 허용 범위는 그대로. **미구현**: 가입·가입 완료·비밀번호 재설정·초대 코드·메일(PR-1(c)), 429, 운영자 정지 도구(지금은 DB 직접 갱신만), `/auth/me` 의 계정 정보 필드(프런트 PR). **미검증**: 유휴 30분 만료의 HTTP 시험(컨테이너가 관리하고 Boot 가 분 단위로 반올림해 시험하지 않음, 설정 값은 부팅 가드가 검사), 부하(요청마다 DB 1회), 분산 크리덴셜 스터핑(잔여 위험, 결정 D 에서 수용). **잔여 위험(CTO 검토 2026-12-03, 수용)**: 로그인 중 DB 오류도 실패로 계수된다(보수적, 긴 장애 직후 정상 사용자가 지연을 볼 수 있음); 표가 가득 차면 새 키마다 O(n) 정리(1만 건, 분산 공격 규모에서만); 정지 계정의 올바른 비밀번호는 쌍 지연을 초기화한다(지연 중에는 평가하지 않아 우회 아님). 없는 계정의 더미 해시는 인코더 기본 비용(10)이므로 저장된 해시의 비용이 다르면 응답 시간으로 계정이 드러날 수 있다 — 계정 해시는 반드시 같은 인코더 기본 비용으로 만든다(가입 PR-1(c)·수동 계정 절차). 운영 DB 에 V3 를 적용할 때 `actors` 유일 제약 추가가 `actors` 에 짧은 강한 잠금을 건다(표가 작아 영향 미미, 운영 적용은 별도 승인).
  - **B0-β 접근 계약 [개정 B0-β, CEO 결정 2026-11-23 · 미구현]** (외부·초대 사용자 접근을 허용하기 위한 요건이며, B0-α 에는 인증 요건(항목 1·2·3·5·6·8·9)이 적용되지 않는다. 단 각 항목에 명시한 [B0-α] 문구는 B0-α 에 적용된다(CEO 결정 2026-11-23, 단계 분리). 비인증 항목(415→413 판정 순서·요청 크기 상한 등 현재 구현)은 B0-α 에서도 계속 적용된다. 항목 5의 local 프로파일 개발 사용자 제공자·`DevUserGuard` 불변은 단계와 무관하다(**[개정 2026-11-25]** "불변"은 기존 인증 가드의 의미와 안전 조건을 약화하지 않는 공통 판정부 추출과 명시적 보강을 허용한다). 공급자·초대·세션 방식과 OIDC·세션·CSRF·계정 스키마의 세부는 B0-β 구현 시점까지 보류한다. 참고(초안, 미승인): `MVP-SCOPE-v02.md` §13-A):
    1. **기본 거부, 전체 로그인 벽.** 운영(비로컬)에서 모든 요청은 서버가 검증한 인증 결과가 **승인 상태**일 때만 컨트롤러에 도달한다. GET·HEAD 포함. 존재하지 않는 경로·허용되지 않는 메서드도 익명이면 404·405 가 아니라 401 `UNAUTHENTICATED` 이다(경로 존재 여부를 알리지 않는다).
    2. **구현 위치 요건.** 판정은 핸들러 매핑보다 앞선 **서블릿 필터(또는 동등한 전역 계층)** 에서 하며 **공개 허용 목록**에 없는 요청은 모두 인증을 요구한다("`/api/**` 만 막는 방식"과 인터셉터 확대는 쓰지 않는다 — 경로 정규화 변형 관찰, `ApiMappingInvariantTest` 의 한계). 공개 허용 목록은 SPA 정적 파일과 로그인 경로만이다.
    3. **정적 SPA 번들은 공개다.** 로그인 화면을 띄우려면 번들은 인증 없이 제공된다. 번들에는 비밀값·목업 데이터가 없어야 한다(`MVP-SCOPE-v02.md` §9, 게이트 12). 벽 정책은 번들 비공개를 뜻하지 않는다. [B0-α] 번들은 Spring Boot 정적 리소스 제공(`spring.web.resources.static-locations`)으로 같은 출처에서 제공되고 SSH 터널을 통한 운영자 1명만 접근한다. 서버 모드(`VITE_DATA_SOURCE=server`, 빌드 시점 값) 빌드여야 하며 빠지면 목업이 서버 데이터처럼 보인다. 게이트 12 의 전체 검증(번들에서 목업 도달 불가)은 B0-β 외부 노출 전 요건이다.
    4. **판정 순서 유지.** 415(타입) → 413(크기) → 401(인증 벽) → 403(`ACCOUNT_NOT_APPROVED`) → 컨트롤러(CEO 승인 2026-10-30 순서 불변). 크기 검사가 인증보다 먼저이므로 익명 요청이 413·415 WARN 로그를 만드는 문제는 인증 필수로 줄지 않는다(프록시 상한·로그 레벨은 배포 단계 항목).
    5. **부팅 가드.** [B0-β] 운영 프로파일에서 인증 설정이 없거나 형식이 틀리면 부팅을 거절한다(게이트 2). 런타임 기본값(제공자 없음 = 전부 401)은 2차 방어다. local 프로파일의 개발 사용자 제공자와 `DevUserGuard` 는 변경하지 않는다. [B0-α] 인증 설정이 없으므로 위 가드는 적용되지 않는다. **[개정 2026-11-25, PR B]** 부팅 가드는 (가) 모든 프로파일의 **루프백 바인딩 가드**(`LoopbackBindingGuard`, 아래 "부팅 가드" 참고)와 (나) local 의 `DevUserGuard`(local 단독 + 숫자 루프백 + 개발 사용자 id 필수)다. 비로컬 프로파일의 외부 접근 차단은 배포 조건(B-1)과 이 코드 가드가 함께 보장한다. (이전 문구 "현행 `DevUserGuard` 가 유일한 부팅 가드다. 비로컬 프로파일의 외부 접근 차단은 코드가 아니라 배포 조건(B-1)으로 보장한다"는 2026-11-23 기록으로 보존한다.) B0-β 전환 방향(미구현, 별도 보안 설계·승인 대상): 인증 구성과 바인딩 조건을 연계해 승인된 인증이 켜진 배포에서만 비루프백 바인딩을 허용하도록 루프백 바인딩 가드를 교체한다.
    6. **사용자 상태.** 인증 없음·만료·위조 → 401, 인증됨이나 미승인·비활성·HUMAN `actors` 행 없음 → 403 `ACCOUNT_NOT_APPROVED`, 승인됨 → 정상(actor 는 `kind=HUMAN` 이어야 하며 사람이 AI actor 로 인증될 수 없다). [B0-β] `CurrentUserProvider` 는 "없음 / 미승인 / 승인+actorId" 세 상태를 표현할 수 있어야 한다(타입 설계는 B0-β 구현 PR). [B0-α] 현행 `CurrentUserProvider` 를 변경하지 않으며 사용처가 없는 3상태 타입을 미리 만들지 않는다.
    7. **헬스 체크.** B0-α·B0-β 모두 앱 수준 health 엔드포인트를 두지 않는다(호스팅 측 점검 사용: 프로세스·포트 확인). B0-α 에서 읽기 API 를 점검에 쓰는 것은 운영자 편의이며 계약이 아니다. B0-β 에서는 벽 때문에 익명 점검이 401 이다.
    8. **CORS.** **같은 출처 배포를 우선한다(CEO 결정 2026-11-23, 설계 방향이며 호스팅·도메인 확정 전에는 확정이 아니다):** 같은 출처 배포라면 B0-β 운영은 `bantero.cors.allowed-origins` 빈 값을 유지한다. 호스팅 결정이 이와 다르면 이 항목을 재검토한다. 익명 OPTIONS 도 벽의 대상이며(필터 단계 401) 같은 출처 전제에서는 preflight 가 없으므로 기존 `CorsConfig`(빈 값이면 매핑 없음)와 충돌하지 않는다. B0-α 는 현행 `CorsConfig`(루프백 http origin 만 허용, 그 외 값은 부팅 거절)를 그대로 쓴다. 쿠키 세션을 택하면 CSRF·`SameSite`·Origin 검사 절을 별도로 추가하고, 토큰 방식이면 불필요하다(공급자 결정 후). `WWW-Authenticate` 전송 여부도 공급자 결정 후 재확인한다.
    9. **작업 조회·댓글 등록.** 승인 사용자 본인 작업만 조회하고 남의 작업·없는 작업은 404 `JOB_NOT_FOUND`(존재 비노출 유지, `stage3-api-db.md`). B0-β 승인 계정에서 댓글 등록의 actor 선검사 실패(HUMAN `actors` 행 없음)는 401 이 아니라 403 `ACCOUNT_NOT_APPROVED` 이다. local 개발 사용자 제공자(B0-α 포함)에서 actor 가 DB 에 없거나 HUMAN 이 아니면 현행대로 401 `UNAUTHENTICATED` 이며 `CommentCreateActorTest` 는 유지한다. B0-β 구현 PR 은 local 동작을 보존하는 시험을 함께 둔다.
    10. **승인 취소·탈퇴 후 기존 댓글의 작성자 표시**는 ADR 0004 와 충돌하지 않게 후속 결정한다(이 개정이 정하지 않는다).
    11. **구현 시 대체될 시험(계획만, 이번 개정에서 코드·시험은 바꾸지 않는다, 항목별 CEO 승인 필요):** `CanDeleteFailClosedTest`(운영형 설정에서 읽기 전부 401), `AiJobAnonymousTest`(익명 401, 타인 작업 404), `AnonymousHttpSmokeTest`·`WriteAuthApiTest`(익명의 모든 메서드·경로 401, 415/413 선행 순서 유지, GET·HEAD·미등록 경로·405 경로·경로 변형 포함). 제거·완화가 아니라 더 엄격한 시험으로 대체한다. 목록에 추가: B0-β 승인 계정의 `CommentCreateActorTest` 변형(actor 없음 403 `ACCOUNT_NOT_APPROVED`). local 의 401 시험은 유지한다. `ApiMappingInvariantTest` 는 `RequestMappingHandlerMapping` 만 보는 한계가 있으므로 유지 여부와 필터형 벽 시험과의 역할 분담은 구현 PR 에서 정한다(미정). 새 시험 후보: 로그인 허용목록 정확 일치, 경로 정규화 변형, 익명 OPTIONS, `/error` 직접 GET(허용목록 밖이므로 401).
    12. **구현 PR 전에 계약으로 확정해야 하는 요건(이 개정은 정하지 않는다, 인증 공급자 결정 `MVP-SCOPE-v02.md` §13-A 이후 CEO 승인):**
        - **로그인 경로·방식·메서드.** 현재 `JsonOnlyWriteFilter` 는 경로 조건 없이 모든 쓰기 요청에 JSON 을 요구하고 판정 순서상 허용목록보다 앞서므로, form 이나 비JSON 쓰기 로그인은 415 로 막힌다. 로그인이 JSON 이어야 하는지 또는 그 경로를 이 필터에서 명시 예외로 둘지(별도 승인 필요, §7 "한계·확장" ①)를 정해야 한다. OAuth 콜백 같은 GET 은 허용목록 경로로 취급해야 한다.
        - **허용목록은 접두사가 아니라 정확 일치**여야 하고, 판정은 경로 정규화 후에 한다(`;` path parameter, `//`, `%2e%2e`, 대소문자, 후행 슬래시 변형 처리 규칙). 정적 파일의 허용 범위(디렉터리 또는 확장자)와 SPA 폴백(딥링크 → `index.html` 포워드)이 허용목록에 포함되는지, 포워드 결과가 `/api` 로 이어지지 않는지도 함께 정한다. 정적 파일 제공 위치는 호스팅 결정 사항이다. B0-α 는 Spring Boot 정적 리소스 위치 설정(`static-locations`)으로 번들을 제공한다(커스텀 코드 없음, 대상 VPS 미검증). SPA 폴백과 허용목록 정확 일치는 B0-β 구현 PR 에서 정한다(B0-β 요건은 약화하지 않는다).
        - **`/error`.** 외부에서 `/error` 를 직접 요청하면 허용목록 밖이므로 401 이다(내부 오류 디스패치는 영향받지 않게 한다).
        - **필터 순서.** 새 필터는 `RequestSizeLimitFilter` 뒤에 두고, 오류 응답은 기존 `ErrorResponseWriter` 형식을 재사용한다. 403 판정에 DB 조회(`actors` 행 확인)가 필요하면 401(인증 검증)이 먼저 끝난 뒤에만 수행해 익명 요청이 DB 부하를 만들지 않게 한다.
        - **구현 방식은 Spring Security 도입 방향이다(CEO 결정 2026-11-23 설계 방향, 계약 반영 S-12 는 CEO 승인 2026-11-23).** 인증 공급자와 독립된 계약 요건(위 1~9)을 만족해야 한다. 의존성 추가와 세부 구성(필터 순서, 방화벽 거절 응답, CSRF 판정 순서, 오류 형식)은 구현 PR 전 CTO 검토와 별도 CEO 승인이 필요하다. 직접 만든 필터는 채택하지 않는다.
  - **[현재 동작 — B0-α 에서 유효하며 B0-β 구현 시 아래 "B0-β 접근 계약" 항목 1·4·9 가 대체한다: 인터셉터는 전체 로그인 벽 필터로, 405 선행은 익명 401 로, 댓글 등록의 actor 없음 401 은 403 `ACCOUNT_NOT_APPROVED` 로 바뀐다. 이 문단의 이력 기록은 보존한다]** **[구현됨]** 쓰기 API는 사용자가 없으면 401 `UNAUTHENTICATED`로 거절한다. `/api/**`의 GET·HEAD·OPTIONS가 아닌 모든 요청에 인터셉터(`WriteAuthInterceptor`)가 걸려 컨트롤러·본문 파싱보다 먼저 판정하고, 컨트롤러는 `CurrentUserProvider.requireActorId()`로 사용자를 얻는다(`Optional.get()` 금지). 등록된 모든 비-GET 매핑이 익명에서 401인지 `WriteAuthApiTest`가 전수 검사한다. 없는 경로로의 쓰기도 익명이면 401이다(정적 리소스 핸들러에도 인터셉터가 걸림). 다만 익명에게 경로 존재 여부가 완전히 가려지지는 않는다: 존재하는 경로의 메서드 불일치는 405 로 먼저 나온다(보안 우회는 아님 — 컨트롤러가 실행되지 않는다). `consumes` 를 달지 않았다(결정은 이월). 실제 HTTP(RANDOM_PORT) 스모크(`AnonymousHttpSmokeTest`·`LocalHttpSmokeTest`)와 `/api` 밖 쓰기 매핑 불변식(`ApiMappingInvariantTest`, 예외 `/error`)은 **구현·확인됨(2026-10-30)**. 아래 "실제 HTTP 관찰" 참고. **[구현됨·CEO 승인 2026-10-30]** 개발 사용자 actor 가 DB 에 없거나 HUMAN 이 아니면 **댓글 등록은 401 `UNAUTHENTICATED`**(FK 위반 500 과 AI 명의 댓글 방지, 로그에 사용자 ID·본문 없음, `CommentCreateActorTest`). 삭제는 이 선검사를 하지 않고 소유권 403/404 로 처리한다(§3.4). **[개정 B0-β r2, 2026-12-01]** 이 문단의 "항목 1·4·9 대체(전체 로그인 벽 필터, 403 `ACCOUNT_NOT_APPROVED`)"는 "B0-β 접근 계약 개정(2026-12-01)" R1~R3·R5 와 원문 항목별 처분표(항목 9)로 대체됐다.
  - 같은 호스트의 리버스 프록시가 루프백으로 포워딩하는 배포에서 local이 켜지면 루프백 가드가 무력해진다(방문자 전원이 개발 사용자). 이 경우 보호선은 프로파일 검사뿐이므로 운영 배포에서 local 프로파일을 막아야 한다(`deploy-review` 점검). B0-β 와 외부 HTTP 경로(공개 리스너·프록시 경유)가 있는 모든 배포에서는 local 프로파일이 계속 금지된다. 이 금지의 유일한 예외는 아래 "B0-α 비공개 배포 조건"(**2026-12-01 종결**, 재사용 금지)(SSH 터널 접근만 있는 단일 운영자 리허설, CEO 승인 2026-11-23)이며 리버스 프록시는 B0-α 기본 구성에 포함하지 않는다(B-2).
  - 부팅 가드: local이 켜졌을 때 (a) 유효 프로파일이 `local` 단독이 아니면(예: `prod,local`) 거절, (b) 최종 Environment의 `server.address`가 루프백(`127.0.0.1`, `::1`, `localhost`)이 아니거나 비어 있으면 거절한다. 프로파일 이름은 환경변수로 켤 수 있어 보안 경계가 아니고, 루프백 검사가 최종 방어선이다. 설정 `bantero.dev-user.id`가 없거나 비었거나 UUID가 아니면 부팅 실패(fail-fast). **[개정 2026-11-25: (b) 의 `localhost` 허용은 폐지됐다 — 숫자 루프백만 허용, 아래 "루프백 바인딩 가드"]**
  - **루프백 바인딩 가드 [개정 2026-11-25, CEO 결정, PR B · 구현됨]**: (1) `application.properties` 의 기본값은 `server.address=127.0.0.1` 이다. (2) **모든 프로파일**(미지정·빈 값·`default`·비로컬 포함)에서 최종 Environment 의 `server.address` 가 비어 있거나 **숫자로 표현된 루프백 주소**(예: `127.0.0.1`, `127.0.0.2`, `::1`, IPv4-mapped `::ffff:127.0.0.1`)가 아니면 기동을 거절한다. **`localhost` 등 이름은 해석 결과에 의존하므로 거절한다**(위 (b) 의 `localhost` 허용을 이 개정으로 강화한다. local 의 `DevUserGuard` 도 같은 공통 판정을 쓴다). 와일드카드(`0.0.0.0`, `::`)·비루프백 주소·호스트명도 거절한다. (3) local 이 유효 프로파일(`spring.profiles.default` 로 켜진 경우 포함)이면 `DevUserGuard` 검증을 함께 실행한다. (4) 가드는 BeanFactoryPostProcessor 로 **DataSource·Flyway·웹 서버 등 일반 빈보다 먼저** 실행되어 DB 연결 전에 거절하며, 빈을 조회·생성하지 않는다. `DevCurrentUserProvider` 생성자의 검증은 이중 방어로 유지한다. (5) 거절 메시지에는 설정 값·비밀을 담지 않는다. (6) 환경변수(`SERVER_ADDRESS`)·명령행 인자 등 우선순위가 반영된 최종 값을 검사한다. 프로파일 필수 지정과 전체 프로파일 허용 목록은 채택하지 않았다(CEO 결정 2026-11-25). B0-β 인증과 공개 서비스 바인딩 허용은 별도 보안 설계·승인 대상이다.
  - 사용자 ID는 서버 설정에서만 온다. 요청 헤더·본문·쿼리의 값은 읽지 않는다.
  - `canDelete`는 표시용이다. 삭제 API는 쓰기 시점에 소유권을 다시 검증해야 한다.
  - 컨테이너에서 개발할 때의 루프백 정책(호스트 포트 매핑 `127.0.0.1:8080:8080` 등)은 Docker 도입 단계에서 정한다. **[개정 2026-11-25]** 단, Docker 도입이 컨테이너 안 비루프백(`0.0.0.0`) 바인딩 허용을 뜻하지 않는다. B0-β 인증·배포 경계 승인 전에는 루프백 바인딩 가드가 적용된다.
- **B0-α 비공개 배포 조건** [CEO 결정·승인 2026-11-23(단계 분리, 문서 반영 승인)] B0-α 는 별도 Linux VPS 에서 local 개발 사용자 구조를 유지하는 운영자 1명의 **일회성 배포 리허설**(최대 48시간)이며 외부 사용자 서비스 제공이 아니다. 외부 사용자의 접근과 공개 서비스 운영은 B0-β 인증 구현 전까지 금지한다. B0-α 의 local 프로파일 사용은 아래 조건에 한한 **단계 한정 예외**이며, B0-β 의 인증 필수 요건·보안 게이트·CTO 필수 리뷰를 면제하거나 약화하지 않는다. 이 문서 반영 승인은 VPS 생성·결제·배포·코드 변경의 승인이 아니다(각각 건별 CEO 승인). **[종결 2026-12-01, CEO 결정]** B0-α 는 2차 실제 VPS 리허설(2026-11-30, α1~α10 PASS)로 공식 통과가 확정돼 **종결됐다**. 확정의 단서(α8 의 §8 양성 대조 미실행에 대한 B-10 개별 면제, α9 동등성 해석, B-2 `listen_addresses=localhost` 를 `'127.0.0.1'` 로 충족한 것으로 보는 해석 등)는 `docs/deploy/b0a/verification.md(비공개 원본 문서)` §13.5 에 있다. 이 절의 예외는 다시 쓰지 않는다: 이후 사람이 접속하는 앱 인스턴스를 띄우는 원격 서버(VPS 등 배포 목적 호스트. 개발자 기기의 로컬 실행과 CI·클라우드 개발 세션의 자동 시험은 제외)(이 범위 문구는 CTO 리뷰 지적을 받아 메인 세션이 작성했고, CEO 의 push·PR 승인(2026-12-01) 범위에 포함됐다)에서 local 프로파일을 쓰려면 새 CEO 결정과 새 근거가 필요하며 이 절과 ADR 0013 을 근거로 삼을 수 없다. 리허설 기간에 CEO 가 승인한 모든 예외·면제·해석·이탈 수용(계약 B-4 개정(2026-11-27)의 파생 스냅샷 허용, `verification.md` §10 의 위험 수용, §13.3 E1~E8 의 처리, §13.5 의 면제·해석, ADR 0013 의 `[ADR 제안 추가분]` 포함)은 B0-β·운영 환경에 승계되지 않는다. `verification.md` §13.5 는 이 종결에 관한 CEO 결정의 기록이며 B0-β 착수의 정의(구현·배포 착수, 설계 문서 작성 제외)와 착수 차단 규칙(§8 양성 대조 E8 선행)을 포함한다. 아래 B-1~B-10·α1~α10 문언은 기록으로 보존하며 이 표기로 바꾸지 않는다. 리허설 통과는 "B0 준비 완료"가 아니다.
  - **B-1 비로컬 운영 금지.** B0-β 인증이 구현·승인되기 전에는 비로컬 프로파일 서버를 SSH 터널 외의 HTTP 경로로 접근 가능한 곳에 두지 않는다. 비로컬 서버는 읽기가 익명에게 열려 있다(위 비로컬 제공자 항). B0-α 서버의 유효 프로파일은 `local` 단독이어야 한다.
  - **B-2 접근 형태.** Java 21 을 직접 실행하고 systemd 로 관리한다. 애플리케이션 HTTP 리스너와 DB 리스너는 루프백에만 둔다(`server.address`, PostgreSQL `listen_addresses=localhost`). 호스트에서 외부로 도달 가능한 포트는 SSH 하나뿐이며 운영자 1명이 SSH 키 인증과 로컬 포트 포워딩(`-L`)으로만 접근한다. 비밀번호·root 로그인을 끄고 `GatewayPorts no` 로 둔다. `ssh -R`·`-g`, 비루프백 바인딩, 리버스 프록시, TLS 종단·도메인은 B0-α 기본 구성에 포함하지 않으며 추가하려면 CEO 의 별도 승인이 필요하다. 방화벽은 incoming 기본 거부에 22/tcp 만 허용한다. 애플리케이션·DB 포트는 외부에서 차단한다.
  - **B-3 사용자.** 사용자는 운영자 1명이며 개발 사용자 신원을 운영자 외와 공유하지 않는다. SSH 접근권이 곧 쓰기 권한이므로 터널 키는 운영자 기기별로 별도 발급하고 복사하지 않는다. 두 번째 사람의 접근은 B0-α 의 종료 조건이다. VPS 에 앱·운영자 계정 외 대화형 계정이 없어야 하고 앱은 전용 비특권 계정으로 실행한다(루프백으로 접근 가능한 다른 로컬 계정은 개발 사용자로 쓰기가 가능하다). SSH 는 `AllowTcpForwarding`·`PermitOpen` 으로 터널 대상을 127.0.0.1:8080 으로 제한하는 것을 권고하며 `sshd -T` 출력을 증거로 남긴다.
  - **B-4 데이터·DB.** 전용 서버·전용 DB·비슈퍼유저 전용 역할을 쓴다. 가상 테스트 데이터만 쓰고 외부 사용자 데이터·실제 개인정보를 넣지 않는다. 비밀(DB 계정 등)은 0600 환경 파일로만 주고 저장소·번들·로그·문서에 기록하지 않는다. **[개정 2026-11-27, CEO 결정, PR C]** (1) 원본 환경 파일 `/etc/bantero/bantero.env` 는 root:root 0600 그대로다. (2) **B0-α 실행 기간에만** root 검증기가 원본을 검증해 만든 파생 스냅샷 `/run/bantero-preflight/app.env` 를 허용한다: 스냅샷은 root:bantero 0640, 상위 디렉터리는 root:bantero 0750 이며, 검증된 10개 설정과 실행 ID 만 담는다. (3) 유닛이 정지한 뒤에는 파생 스냅샷이 없어야 한다. (4) 임시 사본·잔존 사본과 정지 후 남은 비밀은 정당 보관소가 아니다(`verification.md` §8 보관소 3). (5) 이 허용은 B0-β·운영 환경으로 자동 승계되지 않는다. α8 판정 기준은 완화하지 않는다.
  - **B-5 AI·워커·자동 시드 비활성.** 실제 AI 공급자 호출은 없다(ADR 0012 미승인). `bantero.ai.mode=off`, `bantero.ai.worker.enabled=false`, `bantero.seed.on-startup=false` 를 환경변수로 명시한다(local 파일의 기본값 `stub`·`true`·`true` 를 덮는다). 환경변수 이름 오타는 조용히 무시될 수 있으므로 기동 뒤 유효 설정을 대조한다(α4).
  - **B-6 종료·전환 조건.** 다음 중 하나라도 생기면 B0-α 를 끝내고 B0-β 요건(인증 게이트)을 충족하기 전에는 진행하지 않는다: 두 번째 사람의 접근, SSH 터널 외 경로(공개 리스너·프록시·도메인)로 HTTP 또는 정적 번들이 도달 가능해짐, 비루프백 바인딩 필요, 실제 AI 공급자 키·외부 전송, 실제 사용자 데이터, 48시간 초과. **운영자 본인이 SSH 터널(루프백)로 정적 번들과 API 를 조회·등록·삭제하는 것은 외부 제공이 아니며 허용한다.** 종료 시 VPS 와 부속 과금 리소스(스냅샷·IP·볼륨)를 삭제한다(α10).
  - **B-7 초기 데이터.** 자동 시드를 켜지 않는다. 전용 멱등 SQL 로 HUMAN actor 1개(id 는 `bantero.dev-user.id` 와 일치)와 테스트 게시글 1개를 생성하며 Flyway 마이그레이션에 넣지 않는다. 고정 UUID 와 `ON CONFLICT DO NOTHING` 으로 재실행해도 행이 늘지 않는다. SQL 파일의 저장 위치와 실행 역할(비슈퍼유저)은 별도 승인 대상이다. AI actor 는 만들지 않는다(없으면 AI 작업이 만들어지지 않는 것이 정상, 비로컬 AI actor 미보장 정책 D7 과 같은 fail-closed). 이 초기 데이터는 B0-β 의 운영 HUMAN 계정 프로비저닝(운영자 사전 등록)과 AI actor 프로비저닝(AI 게이트)과 다르다.
  - **B-8 프런트 제공.** 서버 모드로 빌드하고 Spring Boot 정적 리소스 제공을 쓴다. Vite 개발 서버와 리버스 프록시는 기본 구성에 포함하지 않는다.
  - **B-9 승인.** VPS 생성·결제·배포·DB 마이그레이션·인프라 변경은 건별 CEO 승인을 받는다(CLAUDE.md). B0-α 런북·systemd·SQL PR 과 VPS 배포는 인프라·보안 경계 변경이므로 CTO 필수 리뷰 대상이다(`docs/workflow.md(비공개 원본 문서)`).
  - **B-10 완료 판정.** B0-α 완료 조건은 아래 α1~α10 이며 PASS 는 대상 VPS(Linux, Yarn 4 빌드, `docs/IMPLEMENTATION-v01.md` §2.1 이 기록한 CEO 승인 정확한 패치의 PostgreSQL 17·Temurin 21)에서 실행해 증거를 남긴 항목만 인정한다. 증거에는 실제 설치 버전(PostgreSQL 패키지 버전 문자열·`select version()`, `java -version`)과 필요한 해시(JDK 체크섬, jar SHA-256)를 기록한다. 실제 버전이 승인 패치와 다르거나, 승인 패치를 설치할 수 없거나, 승인 패치에 알려진 관련 보안 결함이 확인되면 리허설을 중단하고 보고하며 다른 버전·배포판으로 대체하지 않는다. 같은 메이저 안의 패치 변경도 CEO 승인과 회귀 시험이 필요하고 메이저 변경은 별도 설계·계약 승인 대상이다(`docs/IMPLEMENTATION-v01.md` §2.1.1). [버전 문구 개정, CEO 승인 2026-11-24: 종전 문구는 "PostgreSQL 17.11, Temurin 21.0.13" 이었다. 이 개정은 B-1~B-9 와 α1~α10 의 판정 기준을 바꾸지 않는다] 스크래치 환경 실측·계획·코드 확인은 INCONCLUSIVE 다. 하나라도 PASS 가 아니면 B0-α 미완료이며, INCONCLUSIVE 항목은 CEO 의 개별 면제 없이는 완료로 보지 않는다. 증거의 비밀(DB 비밀번호 등)은 마스킹하고 키 이름·값 대조만 기록한다.
    - α1 루프백 바인딩·외부 포트 차단: `ss -ltnp` 에서 8080·5432 가 루프백만, VPS 밖에서 접속 불가, 외부 도달 포트는 22 뿐, `sshd -T` 출력(키 인증만·비밀번호/root 로그인 off·`GatewayPorts no`), 유효 프로파일 `local` 단독, 대상 VPS 에서 `server.address=0.0.0.0`·`local,prod` 부팅 거절 확인, `SPRING_PROFILES_ACTIVE` 빈 값·누락과 `SERVER_ADDRESS` 누락 상태의 바인딩 결과 확인.
    - α2 Flyway V1·V2 적용과 백업·복원: `flyway_schema_history` 2행(success), `pg_dump -Fc`, 새 빈 DB 에 `pg_restore --exit-on-error`, 행 수 일치, 같은 jar 를 복원 DB 에 붙여 validate 통과(PG 서버·클라이언트 버전 일치).
    - α3 전용 멱등 SQL: SQL 보존, HUMAN actor 1개와 게시글 1개, 재실행 시 행 수 불변, Flyway 에 미포함, AI actor 없음.
    - α4 AI·워커·시드 off: 환경변수 명시 후 유효 설정 대조(비밀 마스킹), `ai-worker-` 폴링 스레드 없음, `ai_reply_jobs`·`ai_daily_budgets` 0행, 시드 로그 없음, actors 1행, 댓글 등록 응답 `aiReply=null`.
    - α5 서버 모드 프런트 제공: `VITE_DATA_SOURCE=server` 빌드(Yarn 4), `static-locations=file:<경로>/`, `/`·`/assets/*` 200, 존재하지 않는 경로 404, `/api/v1/...` 정상, 화면이 목업이 아닌 서버 응답.
    - α6 SSH 터널 조회·등록·삭제: 조회, 댓글 등록(201, 재전송 200), 삭제(204), 터널이 운영자 기기 127.0.0.1 에만 바인딩됨(`ss`), 다른 호스트에서 터널 접속 실패(음성 확인).
    - α7 재부팅 복구와 호환 JAR 롤백: systemd 자동 기동·응답, 시드 중복 없음, 같은 마이그레이션 집합(V1·V2)의 이전 jar 로 교체해 기동·데이터 유지·validate 통과, `RestartSec`·`StartLimit*`, 재부팅 후 유효 프로파일 `local` 단독·루프백 바인딩 재확인.
    - α8 비밀 노출 점검: 환경 파일 0600·저장소에 없음, `ps`·journal·애플리케이션 로그·백업 덤프·셸 히스토리에 비밀 없음, 백업 파일 0600.
    - α9 기존 검증: 배포 jar 커밋의 백엔드 `./gradlew clean build` 와 같은 실행 직후 `test_summary.py` 출력, 프런트 `yarn typecheck`·`yarn test`·`yarn build`. 증거는 CI 또는 빌드 머신 실행이며 배포 jar 의 SHA-256 과 커밋 SHA 를 대조한다.
    - α10 종료: 서버·스냅샷·IP·볼륨 삭제, 운영자 기기의 덤프·SSH 키 폐기 확인.
  - **B0-α 에서 요구하지 않는 것(B0-β 이월):** 이미지 스캔, 로그 전수 점검(게이트 10), 번들 목업 도달 불가 검증(게이트 12), 인증 통합 시험, 429, 사용자별 AI 한도, 외부 AI 전송 동의, 앱 수준 health, 장애 알림. 리허설 통과가 "B0 준비 완료"를 뜻하지 않는다.
  - **미해결 위험(명시).** (1) `DevUserGuard` 는 `SPRING_PROFILES_ACTIVE` 가 빈 값이거나 누락된 경우를 막지 못한다: local 이 아니면 개발 사용자 없이 기동해 읽기는 익명에게 열리고, `SERVER_ADDRESS` 가 없으면 전 인터페이스에 바인딩된다. B0-α 는 코드가 아니라 B-1·B-2(`local` 단독 프로파일·루프백 바인딩·방화벽)와 α1 증거로만 막으며, 코드 가드 보강은 별도 CEO 승인 대상이다. **[개정 2026-11-25, PR B]** 코드 보강됨: 위 "루프백 바인딩 가드"가 빈 값·누락 프로파일에서도 루프백 바인딩만 허용하고 DB 연결 전에 거절한다(앞 문장은 당시 기록으로 보존). 1차 리허설(2026-11-24) G3 결과는 소급 변경하지 않으며, 대상 VPS 실증은 2차 리허설에서 한다(당시 기록. 2차 리허설 2026-11-30 G1~G3 로 실증, `verification.md` §13.1 α1). (2) 비로컬 읽기 개방은 B0-β 부팅 가드와 벽 구현 전까지 문서·절차로만 막힌다. (3) Flyway 는 "미래" 마이그레이션 이력을 무시하므로 옛 jar 가 새 스키마에서 그대로 뜰 수 있다(α7 은 같은 마이그레이션 집합 jar 로만 롤백).
  - **관련 기록(참조).** B0-α 예외의 근거·대안·한계는 ADR 0013(`docs/decisions/adr/0013-b0a-local-profile-exception.md(비공개 원본 문서)`)이 기록한다. ADR 0013 의 상태는 `폐기`(2026-12-01 CEO 사후 승인 후 목적 달성 폐기, 재사용 금지. 그 전에는 `제안`)이며, 이 절의 B-1~B-10·α1~α10 이 계약의 정본이다. ADR 은 이 조건을 변경·완화하지 않고, 다르면 이 절이 우선한다. ADR 이 `승인`으로 바뀌어도 이 계약의 개정은 별도 승인 사안이다. 배포 절차·실행 자산(`docs/deploy/b0a/(비공개 원본 문서)`, `deploy/b0a/(비공개 원본 문서)`)은 이 조건을 따르는 리허설 운영 자료이며 계약 규범이 아니다. 이 참조 추가는 B-1~B-10·α1~α10 의 내용을 바꾸지 않는다.
- **개발 시드(local 프로파일 러너)** [CEO 승인 2026-10-30, 구현됨·`com.bantero.seed`]: 시드 위치는 Flyway 가 아니라 `local` 프로파일 `ApplicationRunner` 다(`backend/README.md`: 시드는 마이그레이션에 넣지 않는다). 운영 DB 에 시드가 들어갈 경로는 없다 — 러너는 `DevUserGuard` 를 통과한 `CurrentUserProvider` 에 의존한다.
  - 범위: 프런트 목업 전부 — 게시글 1, 작성자 5(주말감자·초록컵·긴 닉네임 HUMAN, 나사·토리 AI), 댓글 21(대화 5개, 삭제 2개 c15·c19, 깊이 6). 문구는 목업에서 그대로 옮겼다. [IMPLEMENTATION §4] 의 "AI 시드 댓글 1개" 범위를 **확장**한 것이다.
  - **목업 id → DB 변환 규칙**: 목업의 문자열 id 는 `seed_key` 로 대응한다(`actor:nasa`, `post:sample-1`, `comment:c1`). 행 id 는 `UUID.nameUUIDFromBytes("bantero-seed:"+seed_key)`(UUID v3, 결정적). 개발 사용자(주말감자)만 설정 `bantero.dev-user.id` 의 id 를 쓴다(`seed_key=actor:weekend-potato`). 시드 게시글 id 는 `474bd73f-e258-32a5-a8c7-fc1a0b664f5c` 로 고정이다.
  - 멱등: 모든 INSERT `ON CONFLICT (seed_key) DO NOTHING`. 이미 있는 행(사용자가 지운 댓글 포함)은 건드리지 않고, 삭제 댓글은 처음부터 `DELETED`·`body NULL`·`deleted_at` 으로 넣어 재실행이 상태를 되돌릴 수 없다. 시드 문구를 코드에서 고쳐도 기존 DB 에는 반영되지 않는다.
  - **시각**: 시드 게시글은 처음에만 `분 단위 실행 시각 - 300분`으로 만들고, 모든 댓글은 DB 에 있는 그 게시글의 `created_at + (30 + 목업 minute)분`이다(부분 시드·재실행에서도 형제 순서 유지). 답글은 운영과 같은 `GREATEST(…, 부모 + 1µs)` 규칙을 따른다(계약 §6 문제 A, RT-24 시드 경로). 목업 `minute` 은 엄격히 증가해 평소에는 `GREATEST` 가 드러나지 않으므로, 부모를 미래로 옮긴 부분 시드 테스트가 따로 있다.
  - 시작 시 실행은 프로퍼티 `bantero.seed.on-startup`(기본 true)로 끈다. 통합 테스트는 끄고 `LocalSeeder.seed()` 를 직접 호출한다. 시드는 한 트랜잭션이라 중간 실패 시 전부 롤백된다(`LocalSeederTest`, `@Transactional` 제거 변이를 잡음). `local` 이 아니면 러너와 시더 빈이 만들어지지 않는다(`SeedRunnerWiringTest`).
  - 보호: 개발 사용자 id 를 다른 actor 가 쓰고 있거나 설정이 바뀐 뒤 예전 DB 에 시드하거나 행 수가 기대(actors 5·posts 1·comments 21)와 다르면 **부팅을 중단**한다. `DevUserGuard` 는 DB 대상을 검사하지 않으므로(프로파일·루프백 바인딩만 본다) `SPRING_DATASOURCE_URL` 이 공유·원격 DB 를 가리키면 시드와 개발 사용자 쓰기가 거기에 들어간다 — 시드는 대상 DB 호스트를 로그에 남기고 README 가 경고한다. 비루프백 DB 거부는 CEO 보안 정책 결정 후보로 남긴다 [미결].
- **CORS** [CEO 승인·구현됨 2026-10-30, `web/CorsConfig`]: `bantero.cors.allowed-origins`(콤마 목록)가 **비어 있으면(기본값) 매핑을 등록하지 않아 CORS 헤더가 전혀 붙지 않는다**. `application-local.properties` 에만 `http://localhost:5173`, `http://127.0.0.1:5173`(Vite 기본 포트)을 둔다. 프로파일 이름은 보안 경계가 아니라 환경변수로 어디서든 켤 수 있으므로 **값 자체를 부팅 때 검사**한다: `http://` + `localhost`/`127.0.0.1` + 선택 포트만 허용하고 와일드카드·외부 도메인·https·경로·후행 슬래시·대문자는 고쳐 주지 않고 부팅을 거절한다(메시지에 값 미포함, `CorsConfigTest`, 프로퍼티 경로 포함). 콤마 목록 원소의 앞뒤 공백은 Boot 의 값 변환이 제거하므로 통과한다(시험으로 확인). 허용 메서드 GET·POST·DELETE·OPTIONS, 요청 헤더 Content-Type·Idempotency-Key, 노출 헤더 `X-Request-Id`, 자격증명 없음, maxAge 600, 경로 `/api/**`.
  - 비허용 origin 의 preflight 와 **실제 쓰기도 403** 이고 DB 가 바뀌지 않는다(인증보다 먼저 거절, 실제 HTTP 로 확인). `Origin` 헤더가 없는 요청(curl·서버 간)에는 CORS 가 작동하지 않으며, local 에서는 개발 사용자로 쓰기가 된다(기본 프로파일에서는 401).
  - **교차 출처 쓰기 방어**: 주된 방어는 브라우저의 CORS 다 — `Idempotency-Key` 같은 커스텀 헤더(와 DELETE)는 단순 요청이 아니라 preflight 를 거치고 비허용 origin 은 403 이다. 보조 방어로, 커스텀 헤더 없이 보낼 수 있는 `text/plain`·form·multipart·Content-Type 없음 POST 는 local 에서도 전부 415 이고 DB 가 바뀌지 않는다(실제 HTTP, `LocalHttpSmokeTest` 가 5종 모두 415 로 고정). 이 415 는 이제 `JsonOnlyWriteFilter` 가 컨트롤러 이전에 내린다(2026-10-30, §2). 컨트롤러에 `consumes` 를 따로 명시하지는 않았다(필터가 모든 쓰기 요청에 적용되므로 선택 사항, 문서화 목적일 때만).
  - **실제 HTTP 관찰(2026-10-30, 이 머신, RANDOM_PORT, local)**: 404(없는 경로·없는 게시글)·415·400·406 은 허용 origin 이면 `Access-Control-Allow-Origin` 이 붙는다. **405 에는 붙지 않는다**(브라우저가 상태·본문을 읽지 못함, 후속 PR 후보 — CEO 결정: 문서화 후 이월). `Accept: text/plain` 은 406 이고 본문이 비며 서버 로그에 `handleUnexpected` 실패 WARN(스택, 사용자 데이터 없음)이 남는다. **`/error` 를 직접 요청하면 500 `{"status":999,"error":"None"}`** 이다(`BasicErrorController`, 본문에 내부 정보 없음, 후속 결정 대상).
  - **익명 쓰기 경로 변형(기본 프로파일, 원시 소켓)**: 정상 경로 401. `;` 매트릭스·후행 슬래시·`/api/v1//`·`%2e%2e`·`%61pi` 는 정규화돼 앱에 도달해 401, `//api`·`/API` 는 404(앱), `%2F` 는 컨테이너가 400. 모두 2xx·5xx 가 아니고 DB 불변. 매핑 없는 경로의 익명 쓰기 401 은 서비스 호출 없이 인터셉터만의 결과다(서비스의 `requireActorId` 401 은 별도의 2차 방어).
  - 한계: `ApiMappingInvariantTest` 는 `RequestMappingHandlerMapping` 만 본다. actuator 처럼 다른 HandlerMapping 을 쓰는 의존성이 들어오면 이 시험은 보지 못한다(현재 없음). 위 CORS 헤더 유무(405 만 없음)는 관찰이며 시험이 단언하지 않는다.
  - 이월: DNS rebinding(Host 헤더 검증 없음 — 공격자 도메인이 `127.0.0.1` 로 재바인딩되면 브라우저는 동일 출처로 보아 CORS 를 거치지 않는다, local 한정) [CEO 이월 승인].
- **요청 크기 상한** [CEO 승인 2026-10-30·구현됨, `web/RequestSizeLimitFilter`]: 쓰기 요청(GET·HEAD·OPTIONS 외, 경로 조건 없음)의 본문은 **16 KiB**(`bantero.request.max-body-bytes`, 허용 범위 16 KiB~1 MiB, 밖이면 부팅 거절 — 0·음수를 무제한으로 읽지 않는다). 근거: 정상 최악 요청은 1,000 코드 포인트를 전부 서로게이트 쌍 이스케이프(`\ud83d\ude00`)한 약 12KB + JSON 구조라 16 KiB 안에 들어간다(시험으로 확인).
  - 필터는 `RequestIdFilter` 바로 뒤, 인증 인터셉터보다 앞이다. Content-Length 가 상한을 넘으면 본문을 읽지 않고 413. 길이를 모르는(chunked) 본문은 입력 스트림(`getInputStream`·`getReader`)을 세다가 넘으면 `RequestBodyTooLargeException` 을 던지고, 파서가 이를 `HttpMessageNotReadableException` 으로 감싸 올리면 `GlobalExceptionHandler` 가 원인 체인을 보고 413 으로 바꾼다(없으면 400 으로 번역됨 — 변이로 확인). 로그에는 requestId·메서드·선언 길이만 남기고 경로·본문은 남기지 않는다.
  - **한계(실제 HTTP 관찰, 2026-10-30)**: ① chunked 본문은 앱이 **읽을 때만** 세어진다. 인증이 먼저 거절하는 익명 요청, 본문을 읽지 않는 DELETE 는 chunked 로 큰 본문을 보내도 401·404 등 원래 응답이고 Tomcat 이 응답 뒤 삼킨다(`maxSwallowSize` 기본 2MB 까지). ② 응답 뒤 삼키는 한도를 넘는 큰 본문(수십 MB)은 클라이언트가 413 을 읽기 전에 연결이 끊길 수 있다(시험은 413 또는 연결 종료 + DB 불변). ③ `Expect: 100-continue` 로 5MB 를 보내는 curl 은 `100 Continue` 를 먼저 받고 본문을 전송한 뒤 413 을 받는다(Tomcat 이 100 을 먼저 보냄, 실제 서버 관찰) — 서버는 본문을 앱에서 읽지 않지만 클라이언트는 전송한다. ④ 상한 이하로 선언하고 덜 보내는 요청(slowloris)은 크기 문제가 아니며 Tomcat connection-timeout 에 의존한다. ⑤ 필터가 낸 413 에는 CORS 헤더가 붙지 않는다(`Access-Control-Allow-Origin` 없음 확인, 405 와 같은 이월). 정상 클라이언트는 1,000자 제한 때문에 상한에 닿지 않아 영향이 작다.
  - **해결(2026-10-30): chunked 큰 form 500 → JSON 전용 415**. 원인은 `org.apache.tomcat.util.http.InvalidParameterException`("Parameters were not parsed because the size of the posted data was too big…", `Request.readChunkedPostBody`)이었다. `@RequestBody` 인자 해석(`ServletServerHttpRequest.getBodyFromServletRequestParameters` → `getParameterMap`)이 form 본문을 파라미터로 읽으려 Tomcat 파서를 부르고, 그 파서는 크기 상한 래퍼를 거치지 않고 본문을 직접 읽다가(Tomcat `maxPostSize` 기본 2MB 이하 chunked form 은 16 KiB 상한 없이 읽힐 수 있었다고 스택에서 추론, 실제 2MB 이하 시험은 하지 않았다 [미검증]) 한도를 넘으면 예외를 던졌고 `handleUnexpected` 가 500 으로 바꿨다. 이제 `JsonOnlyWriteFilter`(§2 415)가 form·multipart 를 체인 진입 전에 거절해 Tomcat 파라미터·파트 파서, DELETE 의 `FormContentFilter`, multipart resolver 가 이 API 에서 본문에 도달하지 않는다. JSON Content-Type 본문은 Tomcat 이 파라미터로 파싱하지 않고 [미검증: Tomcat 은 POST 이면서 `application/x-www-form-urlencoded` 일 때만 본문을 파싱한다는 구현 지식이며 시험으로 고정하지 않았다. `@RequestParam` 을 가진 POST 컨트롤러나 `HiddenHttpMethodFilter` 를 도입하면 재검토한다] `CountingRequest` 가 chunked·거짓 길이를 센다. 시험으로 고정: 3MB·1MB·16 KiB+1·1KB chunked form, Content-Length 3MB form, 작은 form, multipart(작은 것·3MB, 두 방식), DELETE 의 form, 그 밖의 타입은 모두 415 이고 DB 불변·서버 정상이며(`JsonOnlyHttpSmokeTest`), JSON 16 KiB+1 은 Content-Length·chunked 모두 413 이다. **판정 순서는 415(타입) → 413(크기) → 401(인증)** 이다. 외부 응답이 바뀐 곳: 큰 Content-Length form·multipart 와 DELETE 의 form 본문은 413 에서 415 로, 익명의 form 요청은 401 에서 415 로 바뀌었다. 필터는 본문 없이 Content-Type 만 보내는 DELETE 도 JSON 이 아니면 415 로 거절한다.
  - **한계·확장**: ① 별도 파일 업로드 API 를 추가할 때는 그 경로를 `JsonOnlyWriteFilter` 와 `RequestSizeLimitFilter` 양쪽에서 명시적으로 예외 처리하고 자체 크기 상한을 둔다(지금은 설정 키·예외 목록이 없다. 새 API PR 에서 CEO 승인). ② 415 도 필터 응답이라 CORS 헤더가 붙지 않는다(413·405 와 같은 이월 항목). ③ 415 마다 WARN 한 줄(메서드만)이 남는다. ④ `RequestSizeLimitFilter` 의 "뒤쪽 필터에서 새는 초과 예외 → 413" 변환은 form 이 막힌 뒤 도달 경로가 없는 방어로 남겼다(단위 시험으로만 고정).
  - 413 마다 WARN 한 줄이 남아 익명 요청이 로그 양을 늘릴 수 있다(내용 유출은 없음). 운영 전에 샘플링·레벨을 검토한다. [개정 B0-β, CEO 결정 2026-11-23 · 미구현] B0-β 에서도 415·413 판정이 인증보다 앞서므로 익명 요청이 이 WARN 을 만드는 문제는 인증 필수로 줄지 않는다(`MVP-SCOPE-v02.md` §12-B 의 "인증 필수 후 영향 재평가" 결과). 프록시 본문 상한·로그 레벨은 배포 단계 항목으로 남는다.
  - 역방향 프록시를 둘 때는 프록시 쪽 본문 상한(예: nginx `client_max_body_size`)도 맞춘다(배포 문서).
- 댓글 본문을 로그에 남기지 않는다. Hibernate SQL 바인딩 로그, 요청 본문 로깅은 끈다. PostgreSQL 오류 메시지가 제약 위반 행의 값(본문)을 담을 수 있고 Hibernate 가 이를 `org.hibernate.orm.jdbc.error` 로거로 WARN 출력함을 확인해 이 로거를 껐다 [검증됨·`CommentCreateLogLeakTest`]. 500 의 원인은 예외 클래스·SQLState·앱 코드 위치로만 남긴다.

## 8. 테스트 [방향 승인: Testcontainers 기본]
- 기본은 **Docker + Testcontainers PostgreSQL**. 스파이크 시점에 Colima(Docker 엔진)와 Gradle 8.14.6을 설치해 스파이크 테스트를 실행했다. 정식 회귀 테스트는 대부분 작성됐다(`stage2-regression-test-plan.md`의 각 행이 범위와 한계를 적는다. 미작성은 RT-23·26·27). 실행하지 못한 테스트는 "미실행"으로 보고하며 성공으로 간주하지 않는다.
- Boot 4.1.2 + Testcontainers 2.0.5 + `@ServiceConnection` 구성은 스파이크 코드에서 동작했다. Colima에서는 `DOCKER_HOST`, `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE`가 필요했다 [검증됨·Spring S1, 이 머신 단일 구성]. CI·Docker Desktop은 [미검증].
- **필수 검증**: JPA/Hibernate 경로의 동작(PESSIMISTIC_READ, 네이티브 `INSERT … SELECT`, 생성 컬럼 매핑)과 다중 트랜잭션 테스트는 구현 단계에서 처음 수행한다. SQL 수준 스파이크 결과로 대신하지 않는다.
- 최소 세트:
  - 빈 DB에서 마이그레이션과 `validate`. 시드 2회 실행 시 행 수 불변.
  - 같은 키 순차·동시 재전송 → 댓글 하나. 같은 키+다른 본문, 다른 게시글에서 같은 키 → 409.
  - 삭제 후 같은 키 재전송 → 본문 비노출(`DELETED`).
  - 다른 게시글 댓글을 부모로 → 404, **DB 복합 FK도 단독으로 막는지**(서비스 검증을 우회해 직접 INSERT).
  - 삭제된 부모 → 409. 삭제 멱등 204. 타인·AI 댓글 403.
  - 삭제와 답글 등록 동시 경쟁에서 삭제된 부모 아래 답글이 없음.
  - 1,000/1,001 코드 포인트와 이모지, NUL → 400.
  - 커서 페이지네이션(RT-24·25·26): **커서 이후 시각에 커밋된** 삽입에서 중복·누락 없음(문제 B의 한계 범위 밖은 보장하지 않음, RT-26이 한계를 특성 테스트로 명시), 같은 `created_at`에서 안정 순서, 앞쪽 N개 답글에 조상 포함(문제 A), 마이크로초 커서, 필터별 `threadCounts` 일치 [제안]. 필터 변경 시 이전 커서 거절은 선택 사항이다(필터를 커서에 포함하는 안은 [미확정]).
- 각 항목의 테스트 ID·우선순위·상태는 `docs/contracts/stage2-regression-test-plan.md`를 본다.
  - 멱등성 재생: 최초 성공 뒤 부모가 삭제돼도 같은 키 재전송은 200(재검증 없음) [제안].
  - 고립 서로게이트(JSON `\ud800`)와 NUL → 400이어야 함. 서비스 검증이 없으면 Jackson은 통과시키고 PostgreSQL은 NUL을 거절(500), 서로게이트는 `?`로 변조 저장한다 [검증됨·Spring S6·S7] (RT-10).
  - 삭제된 원댓글·답글이 자리표시자로 남고 `replyCount`·`threadCounts` 정의와 일치.
  - 악성 HTML이 이스케이프 없이 저장되고 JSON으로 그대로 반환(렌더링 안전성은 프런트).
- `IMPLEMENTATION-v01.md` §11의 AI 작업·예산·재시작 행은 3단계 검증이며 2단계 완료 보고에 넣지 않는다.

## 9. 후속 프런트 연동 단계의 변경 (2단계에서는 하지 않음)
2단계(백엔드)는 프런트를 바꾸지 않는다. 아래는 후속 연동 단계(`IMPLEMENTATION-v01.md` §10의 4번)에서 필요한 변경 목록이다.
- 인기순 정렬 UI를 서버 연동 화면에서 비활성화, `Comment.likeCount`는 Mock 전용으로 분리하거나 제거(`post.ts:23`, `commentView.ts:23`, `CommentItem.tsx:60`).
- 서버 순서 존중: `compareOldest`의 `Date.parse`+`localeCompare` 재정렬(`commentView.ts:19`)을 서버 모드에서 사용하지 않는다. 호출 지점은 `buildThreads` 안의 `commentView.ts:58,81,87,92`이며 모드 분기가 필요하다.
- 전체 댓글 수는 `countComments`(`commentView.ts:98`, 로드된 항목만 셈) 대신 서버의 `commentCounts.total`을 쓴다.
- 타입: 프런트 `Comment`에 `postId`, `canDelete`가 없고 `Post`에 `commentCounts`, `threadCounts`, `isSample`, `body`가 없다(`post.ts`). 어댑터에서 처리한다.
- **부모가 없는 답글이 화면에 표시되는 문제**(커서 한계, FT-01): 지연 커밋으로 부모가 누락된 답글이 도착할 수 있다. 답글을 버리지 않고 원댓글 아래에 임시 표시하며, 목록을 **처음부터 다시 조회**하거나 새로고침하면 부모가 와서 정상 위치로 옮긴다. 같은 커서로 이어 받는 "더 보기"로는 누락된 부모가 도착하지 않는다(부모가 커서보다 앞의 시각이다). 이는 정상 페이지네이션의 해결책이 아니라 알려진 한계에 대한 일시적 표시다. 연동 단계의 테스트 항목으로 추가한다(`stage2-regression-test-plan.md` FT-01~07).
- 초안 저장소는 본문과 답글 대상만 저장하고 `Idempotency-Key`는 저장하지 않는다(`IMPLEMENTATION-v01.md` §5.3). 새로고침 후에도 "같은 키 유지"(§5.2)가 성립하려면 키 보관 방식을 연동 단계에서 정한다. **결정(2026-10-30, 서버 모드 등록 PR)**: 서버 모드 초안은 `sessionStorage` 의 `bantero:draft:server:{postId}` 에 `{body, replyTo:{id, authorName}, submit:{key, body, replyToCommentId}}` 로 보관한다(인증이 없어 사용자 id 없음, 인증 도입 때 키 체계 변경). 같은 본문·같은 답글 대상이면 같은 키를 재사용하고 편집하면 새 키를 쓰며, 성공하거나 초안을 비우면 지운다. 연결 실패·타임아웃·5xx 는 같은 키로 재시도하고 확정 실패(4xx)는 키를 버린다. 서버 모드의 답글 대상은 첫 페이지만 로드되므로 목록 id 로 검증하지 않고 서버(404 `REPLY_TARGET_NOT_FOUND`·409 `REPLY_TARGET_DELETED`)가 판정한다.
- **삭제 연동 구현(2026-10-30, 서버 모드)**: 본인 댓글(서버 `canDelete`)에 삭제 버튼, 인라인 2단계 확인(`DESIGN.md` §5.7). 204 후 로컬에서 자리표시자로 패치하고 헤더 수는 `fetchPost` 재조회로 갱신한다. 403·404 는 고정 문구로 안내하고 목록을 다시 읽는다. 삭제한 댓글이 답글 대상이면 대상만 해제한다. API·소프트 삭제 정책은 바뀌지 않는다.
- 필터 숫자를 `threadCounts`로 대체하고 필터 변경 시 커서 초기화.
- Post 어댑터: 프런트 `Post.authorOpinion` → `body` 이름 통일(CEO 2026-10-30), `category` 그대로, `source` 는 null 로 받아 SourceCard 대신 `isSample` 배지(§3.1 표).
- `commentView.ts:28` 주석 수정("최상위 댓글은 자기 id" → `null`).

## 10. 남은 쟁점

**결정 권한**: 승인된 ADR과 외부 API 동작을 바꾸지 않는 세부 기술 설계는 CTO가 검토·권고하고 메인 세션이 정할 수 있다. 기능 범위, 사용자 경험, 데이터 보존, 보안 정책을 바꾸는 항목은 CEO 승인 대상이다(`docs/workflow.md(비공개 원본 문서)`).

**CEO 승인 대상으로 남은 것**
- ~~Post 응답 필드 이름(`body`/`authorOpinion`)과 `source`~~ — **결정(CEO 2026-10-30)**: 프런트를 `body` 로 통일, 응답 `source` 는 null 유지·`isSample` 배지. 둘 다 외부 API 응답 형태를 바꾸지 않는다.
- 후속 프런트 연동 단계의 위치(`docs/PROJECT-STATUS.md(비공개 원본 문서)`).
- ~~생성 컬럼 대안(RT-07, T1m) 채택 여부~~ — **채택(CEO 2026-10-29), V1 에 반영**. 비교 결과는 `docs/spikes/rt07-generated-column.md`.

**CTO 권고 후 메인 세션이 정할 수 있는 것** (외부 API 응답 형태를 바꾸지 않는 범위)
- 본문 정규화 규칙(공백·개행), `request_hash` 직렬화 규칙, `requestId` 생성 방식, 키 만료 정책, 커서에 필터를 포함할지, 내부 쿼리·JPA 매핑.
- 단, 정규화 규칙 중 사용자가 입력한 본문이 달라지는 부분(허용 문자 제한 등)은 UX에 영향을 주므로 CEO에게 보고한다.

**스파이크로 확인된 것** (범위는 각 본문 표기와 `docs/spikes/RESULTS.md`; SQL 수준 vs Spring 단일 구성 vs 단일 시나리오를 구분)
- SQL: 복합 FK의 NULL 처리와 교차 게시글 거절(T1a·T1c), CHECK 제약 일부(T1d–T1i), `char_length` 코드 포인트(T1h), NUL·서로게이트 바이트 거절(T1j·T1k), 생성 컬럼 대안(T1m), `now()` vs `clock_timestamp()`(T2a·T2b), 동률 정렬(T2c), `GREATEST` 방식(T2d·T2e), 정밀도 반올림(T2f), 문제 B 재현(T3), 삭제 경쟁과 `FOR SHARE`(T4a–T4c), `ON CONFLICT` 대기와 DEFERRABLE FK(T5a–T5d), 커서 정밀도와 인덱스 사용(T6a–T6d).
- Spring 스파이크: Flyway+`validate`+Testcontainers(S1), `save()` merge(S2), 읽기 전용 연관 매핑(S3), HQL 튜플 비교(S4), `Instant` 왕복(S5), Jackson 3·JDBC의 NUL·서로게이트 처리(S6·S7), `JdbcTemplate` 선점(S8).

**여전히 [미검증] — 구현 단계의 필수 검증** (`stage2-regression-test-plan.md`)
1. JPA `PESSIMISTIC_READ`가 `FOR SHARE`로 나가는지, 삭제 vs 답글 경쟁의 JPA 경로(RT-22).
2. JPA/Hibernate 경유 네이티브 `INSERT … SELECT GREATEST(…)`(RT-24), 시계 역행·다중 인스턴스.
3. 복합 FK `@ManyToOne` 매핑, 네이티브 `INSERT … SELECT GREATEST` 와 `fk_comments_thread` 의 결합(RT-07·RT-24).
4. JPA/서비스 경로의 멱등성 선점·롤백·재생과 201/200 `createdAt` 일치(RT-12·20·21·33).
5. `xmin` 필터의 일반 동작(연구 후보, 구현하지 않음).
6. 필터 쿼리의 대용량 성능, 다중 인스턴스, 부하, 다른 격리 수준, CI·Docker Desktop·Temurin JDK 환경.
7. 모든 다중 트랜잭션 동작은 단일 시나리오 관찰이다. 정식 다중 트랜잭션 테스트로 반복 확인해야 한다.
