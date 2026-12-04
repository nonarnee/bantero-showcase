-- SPIKE ONLY — 실험용 SQL 이며 프로덕션 마이그레이션이 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
\set A '00000000-0000-0000-0000-0000000000a1'
\set P1 '00000000-0000-0000-0000-0000000000b1'
\set P2 '00000000-0000-0000-0000-0000000000b2'
\echo '== T1a 원댓글(두 컬럼 NULL) 삽입: 복합 FK MATCH SIMPLE 이 NULL을 검사하지 않는지'
insert into comments(id,post_id,author_id,body) values ('10000000-0000-0000-0000-000000000001',:'P1',:'A','root1');
select 'T1a ok' as r;
\echo '== T1b 같은 게시글 답글'
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body) values ('10000000-0000-0000-0000-000000000002',:'P1',:'A','10000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000001','reply1');
select 'T1b ok' as r;
\echo '== T1c 다른 게시글의 댓글을 부모로 (복합 FK가 단독으로 막는지)'
insert into comments(post_id,author_id,root_comment_id,reply_to_comment_id,body) values (:'P2',:'A','10000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000001','cross');
\echo '== T1c2 대조: 단순 FK(comments(id))였다면? -> 별도 테이블로 확인'
create temp table simple_c(id uuid primary key, post_id uuid, parent uuid references simple_c(id));
insert into simple_c values ('20000000-0000-0000-0000-000000000001',:'P1',null);
insert into simple_c values ('20000000-0000-0000-0000-000000000002',:'P2','20000000-0000-0000-0000-000000000001');
select 'T1c2 단순 FK는 다른 게시글 부모를 허용함' as r, count(*) from simple_c where post_id=:'P2';
\echo '== T1d root 한쪽만 NULL'
insert into comments(post_id,author_id,reply_to_comment_id,body) values (:'P1',:'A','10000000-0000-0000-0000-000000000001','half');
\echo '== T1e 자기 참조'
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body) values ('10000000-0000-0000-0000-000000000009',:'P1',:'A','10000000-0000-0000-0000-000000000001','10000000-0000-0000-0000-000000000009','self');
\echo '== T1f ACTIVE인데 body NULL'
insert into comments(post_id,author_id,body) values (:'P1',:'A',null);
\echo '== T1g DELETED인데 body 존재'
insert into comments(post_id,author_id,body,status,deleted_at) values (:'P1',:'A','x','DELETED',now());
\echo '== T1h 코드 포인트 길이: 이모지 1000개 OK / 1001개 거절 (char_length vs octet_length)'
select char_length(repeat('😀',1000)) cl, octet_length(repeat('😀',1000)) oct, length(repeat('😀',1000)) len;
insert into comments(post_id,author_id,body) values (:'P1',:'A',repeat('😀',1000));
select 'T1h 1000 ok' r;
insert into comments(post_id,author_id,body) values (:'P1',:'A',repeat('😀',1001));
\echo '== T1i 빈 문자열'
insert into comments(post_id,author_id,body) values (:'P1',:'A','');
\echo '== T1j NUL 문자'
select convert_from(decode('610062','hex'),'UTF8');
select E'a\\000b';
\echo '== T1k 고립 서로게이트 UTF-8 바이트(ED A0 80)'
select convert_from(decode('eda080','hex'),'UTF8');
\echo '== T1l 루트가 아닌 댓글을 root_comment_id로 지정 (기본 스키마가 막는지)'
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body) values ('10000000-0000-0000-0000-000000000003',:'P1',:'A','10000000-0000-0000-0000-000000000002','10000000-0000-0000-0000-000000000002','bad-root');
select 'T1l 기본 스키마는 root가 답글인 행을 허용함' r, count(*) from comments where id='10000000-0000-0000-0000-000000000003';
