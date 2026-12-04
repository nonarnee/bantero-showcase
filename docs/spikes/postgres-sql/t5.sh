#!/bin/bash
# SPIKE ONLY — 실험용 스크립트이며 프로덕션 코드가 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
Q="docker exec -i pgspike psql -U postgres -d spike -X -q -At"
P1=00000000-0000-0000-0000-0000000000b1; A=00000000-0000-0000-0000-0000000000a1
K=c0000000-0000-0000-0000-0000000000a1
now() { python3 -c 'import time;print(round(time.time(),2))'; }
$Q -c "delete from idempotency_requests; delete from comments where id::text like 'c%' or id::text like 'd%'" >/dev/null
echo "== T5a 같은 키 동시 요청: 첫 트랜잭션이 선점(미커밋)한 동안 두 번째 INSERT … ON CONFLICT DO NOTHING 은 어떻게 동작하는가"
( $Q <<SQL
begin;
insert into idempotency_requests(actor_id,key,request_hash,comment_id) values ('$A','$K','\x01','c0000000-0000-0000-0000-0000000000c1') on conflict (actor_id,key) do nothing returning 'A inserted';
insert into comments(id,post_id,author_id,body) values ('c0000000-0000-0000-0000-0000000000c1','$P1','$A','idem-comment');
select pg_sleep(3);
commit;
SQL
) &
sleep 1; S=$(now)
R=$($Q -c "insert into idempotency_requests(actor_id,key,request_hash,comment_id) values ('$A','$K','\x01','c0000000-0000-0000-0000-0000000000c2') on conflict (actor_id,key) do nothing returning 'B inserted'")
echo "B 결과: [${R:-0 rows (conflict)}], 소요 $(python3 -c "print(round($(now)-$S,2))")s (≈2~3이면 첫 트랜잭션 종료까지 대기)"
echo "B 후속 SELECT(같은 키의 comment_id): $($Q -c "select comment_id from idempotency_requests where actor_id='$A' and key='$K'")"
wait
echo
echo "== T5b 첫 트랜잭션이 롤백되면 두 번째가 선점에 성공하는가"
$Q -c "delete from idempotency_requests; delete from comments where id::text like 'c%'" >/dev/null
( $Q <<SQL
begin;
insert into idempotency_requests(actor_id,key,request_hash,comment_id) values ('$A','$K','\x01','c0000000-0000-0000-0000-0000000000d1') on conflict (actor_id,key) do nothing;
select pg_sleep(3);
rollback;
SQL
) &
sleep 1; S=$(now)
R=$($Q -c "insert into idempotency_requests(actor_id,key,request_hash,comment_id) values ('$A','$K','\x02','c0000000-0000-0000-0000-0000000000d2') on conflict (actor_id,key) do nothing returning 'B inserted'")
echo "B 결과: [${R:-0 rows}] 소요 $(python3 -c "print(round($(now)-$S,2))")s — 단, comment_id FK(DEFERRABLE)가 커밋 시 검사되므로 이 INSERT만으로는 커밋 불가. (아래 5c)"
wait
