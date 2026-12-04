// SPIKE ONLY — 실험용 코드이며 프로덕션 구현이 아니다. 패키지 구조, public 필드, 에러 처리는 의도적으로 단순화했다.
// 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
package spike;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.*;
@RestController
public class EchoController {
    public record In(String body) {}
    public record Out(String body, int length, int codePoints, List<String> hex, Instant createdAt) {}
    @PostMapping("/echo")
    public Out echo(@RequestBody In in) {
        String b = in.body();
        List<String> hex = new ArrayList<>();
        b.chars().forEach(c -> hex.add(String.format("%04x", c)));
        return new Out(b, b.length(), b.codePointCount(0, b.length()), hex, Instant.parse("2026-01-01T00:00:00.123456Z"));
    }
}
