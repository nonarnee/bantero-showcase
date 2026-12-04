# ADR 0007: DB·배포 지침 스킬 도입과 Trivy 도입 시점

- 상태: 승인
- 날짜: 2026-10-29
- 승인자(CEO) / 승인일: CEO / 2026-10-29

## 배경
2단계 백엔드가 main에 들어왔고(#10) DB 설계는 ADR 0002~0005로 확정됐다. Dockerfile·compose·배포 플랫폼·HTTPS·백업 결정은 없다. 취약점·시크릿 자동화도 없다. 도구 후보는 `supabase/agent-skills`와 `aquasecurity/trivy`다.

## 대안
| 대안 | 장점 | 단점/비용 | 위험 |
|---|---|---|---|
| **Supabase postgres 스킬 vendoring(선택)** | 외부 코드 없음, SHA 고정, 자동 호출 끔 | 갱신 수동, references 선별 필요 | 규칙이 ADR과 충돌할 수 있음(ADR 우선 규칙으로 완화) |
| 플러그인 설치 | 설치 간단 | 브랜치 추적, 자동 호출이 모든 Postgres 작업에 걸림 | 내용 변경 |
| `npx skills add` | 간단 | 외부 npm 패키지 실행 | 공급망 |
| **Trivy는 첫 Dockerfile PR에서 도입(선택)** | 스캔 대상이 생긴 시점에 맞춤 | 그 전까지 이미지 스캔 없음 | — |
| Trivy 지금 도입 | 일찍 시작 | 이미지·설정 없음, gradle lockfile 없음 | `trivy-action` 태그 변조 사고(2026-03, 2차 출처 [원문 미확인]) |
| **플랫폼 중립 `deploy-review` 스킬 지금 작성(선택)** | 플랫폼 확정 전에도 점검 기준 확보 | 플랫폼 항목은 나중에 추가 | — |

## 결정 (CEO 2026-10-29 선택·승인)
1. `supabase-postgres-best-practices`를 vendoring한다(저장소 SHA `c9be0e931b7930f7d02126d04774d904c381e7d7`, v1.1.1, MIT). `supabase` 스킬과 RLS·연결 풀링·고급 기능 references는 가져오지 않는다. `disable-model-invocation: true`로 명시 호출 전용. 승인된 ADR·계약이 우선.
2. Trivy는 지금 도입하지 않는다. 첫 Dockerfile/compose PR에서 도입하며, 이때 액션은 **전체 커밋 SHA로 고정**하고 `contents: read`, 시크릿 없음으로 한다. 안전한 버전(사고 보고의 "0.35.0"은 액션 기준으로 보이나 불명확)은 도입 시점에 원문으로 확인한다.
3. GitHub 기본 보안 기능(Dependabot alerts·updates, secret scanning push protection)을 켠다. 설정 변경은 저장소 관리자가 한다.
4. 플랫폼 중립 `deploy-review` 스킬(읽기 전용, 명시 호출)을 둔다. AWS·Kubernetes·Terraform은 도입하지 않는다.

## 스킬 규칙과 현재 설계의 대조 (CTO 검토 반영)
- 일치: 키셋 커서(ADR 0002·0005), `ON CONFLICT`(ADR 0003), `timestamptz`, 짧은 트랜잭션·외부 호출 분리(계약 §4).
- PK: V1은 모든 PK가 `uuid default gen_random_uuid()`(v4)이고 앱도 UUID를 만든다. 스킬은 bigint identity/UUIDv7을 권한다. PG 17.11에는 네이티브 `uuidv7()`이 없다. 정렬은 ADR 0005가 UUID 순서에 의존하지 않으므로 정확성 영향은 없다. **유지가 기본이며 변경 여부는 CEO가 필요할 때 결정한다(근거: 소규모 데이터, ADR 0005).**
- FK 인덱스: `fk_posts_author`, `fk_comments_author`, `fk_idempotency_requests_actor`, `fk_comments_thread`의 `reply_to_comment_id`에 전용 인덱스가 없다. 하드 삭제 경로가 없어(ADR 0004) 위험은 낮고, 사용자별 목록이 생기면 재평가한다. 스키마 변경은 하지 않는다.
- 적용하지 않는 규칙: `DO` 블록 멱등 제약 추가(Flyway와 맞지 않음), 스킬의 제약 이름 예시, ID 타입 항목. 상세는 사본 SKILL.md 적용 주의.

## 영향
`.claude/skills/postgres-best-practices/`, `.claude/skills/deploy-review/`, `docs/tooling.md(비공개 원본 문서)`. 소스·의존성·인프라 변경 없음. 제거: 두 디렉터리 삭제.

## 검증
- 수행: 원본(SHA `c9be0e9`)과 대조 — references 20개·LICENSE 바이트 동일, `SKILL.md`는 변경 두 건뿐. CTO 검토 1회(실행 코드·주입 문구 없음 확인).
- **미실행**: 스킬 실제 호출(`/supabase-postgres-best-practices`, `/deploy-review`)과 자동 호출 비활성 동작. 디렉터리명(`postgres-best-practices`)과 frontmatter `name`이 달라 호출 이름은 시험이 필요하다.
- 미확인: Dependabot·secret scanning 활성화 여부(관리자 작업), Flyway undo 지원. (계약 §7의 local 프로파일 가드는 2026-10-29 구현됨.)
