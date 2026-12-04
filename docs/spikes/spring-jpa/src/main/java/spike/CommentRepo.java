// SPIKE ONLY — 실험용 코드이며 프로덕션 구현이 아니다. 패키지 구조, public 필드, 에러 처리는 의도적으로 단순화했다.
// 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
package spike;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;
public interface CommentRepo extends JpaRepository<Comment, UUID> {}
