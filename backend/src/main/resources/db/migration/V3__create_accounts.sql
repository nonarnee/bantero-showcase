-- V3: B0-β 사람 계정. 계약 docs/contracts/stage2-api-db.md §7 개정 R5, ADR 0014 결정 7, CEO 결정 2026-12-03(A·B).
-- 이 마이그레이션은 accounts 와 actors (id, kind) 유일 제약만 만든다. 이메일 토큰·초대 코드는 PR-1(c) 의 V4 로만 더하고,
-- accounts 에 invite_code_id 를 두지 않는다. 제약 이름은 테스트가 단언하므로 바꾸지 않는다(V1 관례).
-- 시각은 삽입 경로가 항상 명시한다(기본값 없음, V1 관례).

-- 복합 FK 의 대상. id 는 이미 PK 라 중복은 없지만, FK 는 참조 열 조합에 유일 제약을 요구한다.
alter table actors add constraint uq_actors_id_kind unique (id, kind);

create table accounts (
    -- 세션·로그의 계정 식별자. 공개되는 actor UUID 와 분리한다.
    id                  uuid        not null default gen_random_uuid(),
    actor_id            uuid        not null,
    -- 복합 FK 와 체크가 함께 "사람 계정은 HUMAN actor 에만 묶인다"를 DB 가 강제한다(AI actor 로 로그인 불가).
    actor_kind          varchar     not null default 'HUMAN',
    -- 발송용 원문(앞뒤 공백 제거). 토큰 메일은 이 값으로만 보낸다.
    email               text        not null,
    -- 정규화 결과(설계 §5.2 L1). 중복 판정·로그인 조회 전용.
    email_canonical     text        not null,
    -- DelegatingPasswordEncoder 의 bcrypt 형식만({bcrypt}$2a|2b|2y$ + 비용 두 자리 + $ + 53자). 평문·{noop} 저장 사고를 DB 가 거절한다.
    -- 다른 알고리즘으로 바꾸려면 이 체크를 고치는 새 마이그레이션이 필요하다(의도한 승인 지점).
    password_hash       text        not null,
    -- 서버가 정한 동의 문서 묶음의 버전(약관 요약·처리방침 고지·만 14세 자기 확인 문구 포함). 클라이언트 입력을 저장하지 않는다.
    terms_version       text        not null,
    terms_accepted_at   timestamptz not null,
    created_at          timestamptz not null,
    -- 세션 무효화 기준. 세션은 로그인 때 DB 에서 읽은 이 값(마이크로초)을 담고 요청마다 비교한다.
    password_changed_at timestamptz not null,
    suspended_at        timestamptz,
    constraint pk_accounts primary key (id),
    constraint uq_accounts_actor unique (actor_id),
    constraint uq_accounts_email_canonical unique (email_canonical),
    constraint fk_accounts_actor foreign key (actor_id, actor_kind) references actors (id, kind),
    constraint ck_accounts_actor_kind check (actor_kind = 'HUMAN'),
    -- 출력 가능한 ASCII(공백 제외)만, '@' 는 정확히 하나이고 앞뒤가 비어 있지 않음, 254자 이하.
    -- [!-?] = 0x21-0x3F, [A-~] = 0x41-0x7E 라서 두 범위를 합치면 '@'(0x40)만 빠진다. 백슬래시 이스케이프를 쓰지 않는다.
    constraint ck_accounts_email_format check (email ~ '^[!-?A-~]+@[!-?A-~]+$' and char_length(email) <= 254),
    -- 위 형식 + 소문자(DB lower 와 Java Locale.ROOT 소문자화 차이를 피하려고 ASCII 만 허용).
    constraint ck_accounts_email_canonical_format check (
        email_canonical ~ '^[!-?A-~]+@[!-?A-~]+$'
        and char_length(email_canonical) <= 254
        and email_canonical = lower(email_canonical)),
    constraint ck_accounts_password_hash_format check (password_hash ~ '^[{]bcrypt[}][$]2[aby][$][0-9]{2}[$][./A-Za-z0-9]{53}$'),
    constraint ck_accounts_terms_version check (terms_version ~ '^[!-~]{1,64}$')
);
