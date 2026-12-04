#!/bin/bash
# SPIKE ONLY — 실험용 스크립트이며 프로덕션 코드가 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
OUT1=$(mktemp); OUT2=$(mktemp)
Q="docker exec -i pgspike psql -U postgres -d spike -X -q -At"
P1=00000000-0000-0000-0000-0000000000b1; A=00000000-0000-0000-0000-0000000000a1
$Q -c "delete from comments where id::text like '4%' or id::text like '5%'" >/dev/null
echo "== T2a now()(트랜잭션 시작 시각)로 created_at을 채우면: 먼저 시작한 트랜잭션의 자식이 늦게 커밋된 부모보다 이른 시각을 가질 수 있는가"
# B: 먼저 트랜잭션 시작(now 고정) -> 3초 대기 후 자식 삽입. A: 1초 뒤 시작해 부모 삽입+커밋.
( $Q <<SQL
begin;
select 'B now() = ' || now();
select pg_sleep(3);
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body,created_at)
 select '40000000-0000-0000-0000-000000000002','$P1','$A','40000000-0000-0000-0000-000000000001','40000000-0000-0000-0000-000000000001','child-now', now()
 from comments where id='40000000-0000-0000-0000-000000000001';
commit;
SQL
) > "$OUT1" 2>&1 &
sleep 1
$Q <<SQL
begin;
insert into comments(id,post_id,author_id,body,created_at) values ('40000000-0000-0000-0000-000000000001','$P1','$A','parent-now', now());
select 'A parent created_at(now) = ' || created_at from comments where id='40000000-0000-0000-0000-000000000001';
commit;
SQL
wait
cat "$OUT1"
$Q -c "select '결과: child.created_at < parent.created_at ? ' || (c.created_at < p.created_at)::text || '  (child ' || c.created_at || ' / parent ' || p.created_at || ')' from comments c join comments p on p.id=c.reply_to_comment_id where c.id='40000000-0000-0000-0000-000000000002'"
echo
echo "== T2b 같은 시나리오에서 clock_timestamp()(실행 시점 시각)를 쓰면"
( $Q <<SQL
begin;
select pg_sleep(3);
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body,created_at)
 select '50000000-0000-0000-0000-000000000002','$P1','$A','50000000-0000-0000-0000-000000000001','50000000-0000-0000-0000-000000000001','child-clock', clock_timestamp()
 from comments where id='50000000-0000-0000-0000-000000000001';
commit;
SQL
) > "$OUT2" 2>&1 &
sleep 1
$Q <<SQL >/dev/null
begin;
insert into comments(id,post_id,author_id,body,created_at) values ('50000000-0000-0000-0000-000000000001','$P1','$A','parent-clock', clock_timestamp());
commit;
SQL
wait
cat "$OUT2"
$Q -c "select '결과: child.created_at > parent.created_at ? ' || (c.created_at > p.created_at)::text from comments c join comments p on p.id=c.reply_to_comment_id where c.id='50000000-0000-0000-0000-000000000002'"
