// SPIKE ONLY — 실험용 코드이며 프로덕션 구현이 아니다. 패키지 구조, public 필드, 에러 처리는 의도적으로 단순화했다.
// 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
package spike;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;
@Entity @Table(name = "comments")
public class Comment {
    @Id public UUID id;
    @Column(name = "post_id") public UUID postId;
    @Column(name = "author_id") public UUID authorId;
    @Column(name = "root_comment_id") public UUID rootCommentId;
    @Column(name = "reply_to_comment_id") public UUID replyToCommentId;
    public String body;
    public String status;
    @Column(name = "created_at") public Instant createdAt;
    @Column(name = "deleted_at") public Instant deletedAt;
    // 같은 컬럼을 읽기 전용 연관으로도 매핑 (스칼라 필드와 중복 매핑이 허용되는지 확인)
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "reply_to_comment_id", insertable = false, updatable = false)
    public Comment replyTo;
    public Comment() {}
    public String getBody() { return body; }
}
