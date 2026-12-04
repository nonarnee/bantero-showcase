# 스파이크: PostgreSQL·Spring 2단계 계약 검증

2단계(저장 API·DB) 계약의 `[미검증]` 항목을 실제 PostgreSQL 17.11과 Spring Boot 4.1.2 스택에서 실행해 본 **실험 코드와 결과**다.

> **이 디렉터리의 코드는 스파이크 전용이다. 프로덕션 구현이 아니다.**
> 패키지 구조, `public` 필드, 에러 처리, 스키마 이름은 실험 편의를 위해 단순화했다. `backend/`의 정식 구현이 이 코드를 복사해서는 안 되며(**스키마의 정본은 `backend/`의 Flyway 마이그레이션**이고 `spring-jpa/`의 `V1__schema.sql`은 실험용이다), 필요한 동작은 `docs/contracts/stage2-regression-test-plan.md`의 회귀 테스트로 다시 작성한다.

- 결과와 한계: [`RESULTS.md`](RESULTS.md) (분류: 결정적 동작 / 단일 시나리오 / 미검증)
- 실제 실행 출력: [`results/`](results/)
- 이관 계획: `docs/contracts/stage2-regression-test-plan.md`

## 구성
| 경로 | 내용 |
|---|---|
| `postgres-sql/` | SQL 수준 실험. Docker의 PostgreSQL 컨테이너에 `psql`로 실행. Spring·JPA 없음 |
| `spring-jpa/` | Spring Boot 4.1.2 + Hibernate 7 + Flyway + Testcontainers 실험. 최소 Gradle 프로젝트 |
| `results/` | 위 두 실험의 실제 출력(1회차 로그). 로컬 경로·비밀값 없음 |

## 실행 환경 (결과를 얻은 조건)
| 항목 | 값 |
|---|---|
| OS / CPU | macOS 15.7.5, Apple Silicon(arm64) |
| 컨테이너 | Colima 0.10.3(Virtualization.Framework, aarch64), docker CLI 29.9.2, 엔진 29.5.2 |
| DB | `postgres:17.11` (PostgreSQL 17.11 Debian 17.11-1.pgdg13+2), 격리 수준 `read committed`, 시간대 `Etc/UTC` |
| Java | **Oracle JDK 21.0.1** (sdkman). `IMPLEMENTATION-v01.md` §2.1이 정한 Temurin 21.0.13+9와 **다르다** |
| Gradle | 8.14.6 (§2.1과 같음). 래퍼 파일은 저장소에 두지 않았다(아래 참고) |
| Spring Boot BOM 4.1.2 | Hibernate 7.4.13.Final, Flyway 12.4.0, Jackson 3.1.7, Testcontainers 2.0.5, pgJDBC 42.7.14 (`spring-boot-dependencies-4.1.2.pom`) |
| 실행일 | 2026-10-28 ~ 29 |

## 실행 방법

### 1. SQL 실험 (`postgres-sql/`)
필요: Docker 엔진(예: Colima). 호스트에 `psql`은 필요 없다(컨테이너 안의 `psql`을 쓴다).
```bash
cd docs/spikes/postgres-sql
./run-all.sh        # 컨테이너 pgspike 시작 → 스키마 → t1~t6 순서 실행 → 컨테이너 삭제 (약 1분)
```
- 단일 세션 SQL(`t1.sql`, `t1m.sql`, `t2c.sql`, `t5c.sql`, `t6.sql`)을 먼저, 이어서 여러 세션의 타이밍이 필요한 스크립트(`t2.sh`, `t3.sh`, `t3b.sh`, `t4.sh`, `t5.sh`)를 실행한다. 타이밍 스크립트는 `pg_sleep`으로 세션 간 순서를 만든다.
- 개별 실행: `./run.sh schema.sql` 후 `./run.sh t1.sql` 또는 `./t4.sh`(컨테이너 `pgspike`가 떠 있어야 함).
- 비밀값 없음. 컨테이너 비밀번호 `spike`는 일회용이며 포트를 호스트에 열지 않는다.

### 2. Spring 실험 (`spring-jpa/`)
필요: JDK 21, Gradle 8.14.6, Docker 엔진. 래퍼 파일은 커밋하지 않았으므로 먼저 생성한다.
```bash
cd docs/spikes/spring-jpa
gradle wrapper --gradle-version 8.14.6      # gradlew, gradle/wrapper/* 생성 (저장소에 커밋하지 않음)
# Colima 사용 시에만 필요한 환경변수 (Docker Desktop은 불필요할 수 있음)
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
./gradlew test --console=plain              # 최초에는 의존성 다운로드로 수 분
```
- 테스트가 `FINDING:` 줄로 관찰 결과를 출력한다. 탐색용이라 대부분 단언하지 않고 예외를 잡아 출력한다(실패해도 통과할 수 있다). 따라서 **통과 = 관찰이 일치**가 아니라 **출력된 FINDING 내용이 결과**다.
- 생성되는 `.gradle/`, `build/`는 저장소 `.gitignore`에 포함되어 있다.

## 재현성
`RESULTS.md`의 "반복" 열을 본다. 저장소에 보존한 파일 그대로 SQL 실험을 3회, Spring 실험을 2회 다시 실행했고 정규화(시각·UUID 제거) 후 판정이 같았다. 이는 **같은 머신·같은 인터리빙**의 반복이며 다른 부하·다른 OS·다중 인스턴스에서의 재현을 뜻하지 않는다.

## 향후 backend 통합 테스트로 이관할 수 있는 사례
스파이크 코드를 그대로 옮기지 않고, 아래 사례를 `docs/contracts/stage2-regression-test-plan.md`의 테스트 ID로 다시 작성한다.

| 스파이크 | 이관 대상(회귀 테스트 ID) | 이관 형태 |
|---|---|---|
| T1c, T1a, T1d, T1e, T1f, T1g, T1h, T1i | RT-02 ~ RT-06 | DB 제약 테스트(서비스를 우회한 직접 INSERT) |
| T1m | RT-07 | 생성 컬럼 대안을 채택할 때만 |
| T1j, T1k, S6, S7 | RT-10 | API 입력 검증(NUL·고립 서로게이트) |
| T5a, T5b, S8 | RT-12, RT-20, RT-21 | 멱등성·동시성(다중 트랜잭션) |
| T4a, T4b, T4c | RT-22, RT-23 | 삭제 vs 답글 경쟁(다중 트랜잭션) |
| T2a ~ T2e | RT-24 | 부모-자식 시각 보장 |
| T6d, T6a, T6b | RT-25, RT-27 | 커서 정밀도·인덱스 사용 |
| T3 | RT-26 | 알려진 한계를 고정하는 특성 테스트 |
| S1 ~ S5 | RT-01, RT-30 ~ RT-33 | 기동·매핑·쿼리·시각 왕복 |

스파이크에만 남기는 것(이관하지 않음): `xmin` 필터 실험(T3b, 연구 후보), 합성 데이터 EXPLAIN 수치(T6의 행 수와 계획 모양은 데이터 분포에 의존).
