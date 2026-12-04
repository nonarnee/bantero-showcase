package com.bantero.comment;

import com.bantero.actor.ActorKind;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface CommentRepository extends JpaRepository<Comment, UUID> {

    /** 삭제되지 않은 모든 댓글(원댓글+답글)의 작성자 종류별 수. */
    @Query("""
            select new com.bantero.comment.KindCount(a.kind, count(c))
            from Comment c join c.author a
            where c.postId = :postId and c.status = com.bantero.comment.CommentStatus.ACTIVE
            group by a.kind
            """)
    List<KindCount> countActiveByAuthorKind(UUID postId);

    /** 원댓글(삭제된 것 포함)의 작성자 종류별 수. 삭제된 원댓글도 자리표시자로 남기 때문이다. */
    @Query("""
            select new com.bantero.comment.KindCount(a.kind, count(c))
            from Comment c join c.author a
            where c.postId = :postId and c.rootCommentId is null
            group by a.kind
            """)
    List<KindCount> countRootsByAuthorKind(UUID postId);

    /**
     * 원댓글 첫 페이지(등록순). 작성자 종류는 {@code kinds} 로 거른다(필터 없음 = 두 종류 모두). 선택 조건을 {@code :p is null or …} 로
     * 쓰지 않는다: PostgreSQL 이 null 파라미터 타입을 추론하지 못하고 부분 인덱스 사용도 어려워지기 때문이다.
     */
    @Query("""
            select c from Comment c join fetch c.author a
            where c.postId = :postId and c.rootCommentId is null and a.kind in :kinds
            order by c.createdAt, c.id
            """)
    List<Comment> findRootsPage(UUID postId, Collection<ActorKind> kinds, Pageable page);

    /** 원댓글 다음 페이지. 키셋 조건은 행 값 비교 {@code (created_at, id) > (:after, :afterId)} (계약 §3.2). */
    @Query("""
            select c from Comment c join fetch c.author a
            where c.postId = :postId and c.rootCommentId is null and a.kind in :kinds
              and (c.createdAt, c.id) > (:after, :afterId)
            order by c.createdAt, c.id
            """)
    List<Comment> findRootsPageAfter(UUID postId, Collection<ActorKind> kinds, Instant after, UUID afterId, Pageable page);

    /**
     * 각 원댓글의 처음 {@code perThread} 개 답글 id. 결과는 (원댓글, 스레드 안 순서) 순이며 호출자는 이 순서를 그대로 쓴다
     * (id 동률을 Java 로 다시 정렬하면 PostgreSQL uuid 바이트 순서와 달라진다). 대상 스레드의 답글을 모두 읽어 번호를 매기므로
     * 스레드가 아주 커지면 LATERAL 로 바꾼다(개발 규모에서는 문제 없음).
     */
    @Query(value = """
            select t.id from (
                select c.id, c.root_comment_id,
                       row_number() over (partition by c.root_comment_id order by c.created_at, c.id) as rn
                from comments c
                where c.root_comment_id in (:rootIds)
            ) t
            where t.rn <= :perThread
            order by t.root_comment_id, t.rn
            """, nativeQuery = true)
    List<UUID> findFirstReplyIds(Collection<UUID> rootIds, int perThread);

    /** 한 스레드의 답글 첫 페이지(모든 깊이, 등록순). */
    @Query("""
            select c from Comment c join fetch c.author
            where c.rootCommentId = :rootId
            order by c.createdAt, c.id
            """)
    List<Comment> findRepliesPage(UUID rootId, Pageable page);

    @Query("""
            select c from Comment c join fetch c.author
            where c.rootCommentId = :rootId and (c.createdAt, c.id) > (:after, :afterId)
            order by c.createdAt, c.id
            """)
    List<Comment> findRepliesPageAfter(UUID rootId, Instant after, UUID afterId, Pageable page);

    @Query("select c from Comment c join fetch c.author where c.id in :ids")
    List<Comment> findAllWithAuthorByIdIn(Collection<UUID> ids);

    @Query("""
            select new com.bantero.comment.RootReplyCount(c.rootCommentId, count(c))
            from Comment c
            where c.rootCommentId in :rootIds
            group by c.rootCommentId
            """)
    List<RootReplyCount> countRepliesByRoot(Collection<UUID> rootIds);

    /** 부모 행의 상태만 읽는 투영. */
    interface ParentLock {
        String getStatus();
    }

    /**
     * 답글 등록 전에 부모 행을 {@code FOR SHARE} 로 잠그고 상태를 읽는다(계약 §3.4, ADR 0005). 없는 ID 와 다른 게시글의 댓글은 같은 빈 결과다.
     * 상태 필터를 걸지 않는 것은 삭제된 부모(409)와 없는 부모(404)를 한 번에 구분하기 위해서다.
     */
    @Query(value = "select c.status as status from comments c where c.id = :parentId and c.post_id = :postId for share", nativeQuery = true)
    Optional<ParentLock> lockParent(UUID parentId, UUID postId);

    /** 원댓글 삽입. 시각은 DB 시계다. */
    @Modifying
    @Query(value = """
            insert into comments (id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at)
            values (:id, :postId, :authorId, null, null, :body, 'ACTIVE', clock_timestamp())
            """, nativeQuery = true)
    int insertRoot(UUID id, UUID postId, UUID authorId, String body);

    /**
     * 답글 삽입(ADR 0005): 부모를 잠근 뒤 같은 문장 안에서 {@code GREATEST(clock_timestamp(), 부모 시각 + 1µs)} 를 시각으로 쓴다.
     * 루트는 부모의 루트(부모가 원댓글이면 부모 자신)이며 fk_comments_thread 가 DB 에서 다시 검증한다. 부모가 ACTIVE 가 아니면 0행이다.
     */
    @Modifying
    @Query(value = """
            insert into comments (id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at)
            select :id, p.post_id, :authorId, coalesce(p.root_comment_id, p.id), p.id, :body, 'ACTIVE',
                   greatest(clock_timestamp(), p.created_at + interval '1 microsecond')
            from comments p
            where p.id = :parentId and p.post_id = :postId and p.status = 'ACTIVE'
            """, nativeQuery = true)
    int insertReply(UUID id, UUID postId, UUID authorId, UUID parentId, String body);

    /** 삭제 진단용 투영: 락 없이 소유권과 상태를 읽는다. */
    interface Ownership {
        UUID getAuthorId();

        String getAuthorKind();

        String getStatus();
    }

    /**
     * 소프트 삭제(ADR 0004). 단문 UPDATE 이고 {@code status}·{@code body}·{@code deleted_at} 만 바꾼다: 유니크 인덱스(id, post_id, thread_root, seed_key)에
     * 속한 컬럼을 바꾸지 않으므로 행 락이 FOR NO KEY UPDATE 이고, 자식 INSERT 의 FK 검사(KEY SHARE)와 충돌하지 않으면서 답글의 명시적 FOR SHARE 와는 직렬화된다.
     * {@code idempotency_requests} 는 건드리지 않는다. {@code FOR SHARE → UPDATE} 승격은 쓰지 않는다(동시 승격 교착).
     * 작성자가 HUMAN 인 본인의 ACTIVE 댓글만 대상이라 비소유자의 UPDATE 는 행 락을 잡지 않는다. 삭제 시각은 {@code GREATEST(clock_timestamp(), created_at)}.
     */
    @Modifying
    @Query(value = """
            update comments set status = 'DELETED', body = null,
                   deleted_at = greatest(clock_timestamp(), created_at)
            where id = :id and author_id = :actorId and status = 'ACTIVE'
              and exists (select 1 from actors a where a.id = comments.author_id and a.kind = 'HUMAN')
            """, nativeQuery = true)
    int softDelete(UUID id, UUID actorId);

    /** UPDATE 가 0행일 때 원인을 가르는 락 없는 조회(작성자 종류 포함). */
    @Query(value = """
            select c.author_id as authorId, a.kind as authorKind, c.status as status
            from comments c join actors a on a.id = c.author_id
            where c.id = :id
            """, nativeQuery = true)
    Optional<Ownership> findOwnership(UUID id);
}
