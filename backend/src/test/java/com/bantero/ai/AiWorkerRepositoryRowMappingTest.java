package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bantero.ai.AiWorkerRepository.JobRow;
import com.bantero.ai.AiWorkerRepository.RowMappingException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 행 매퍼의 MAP 단계 세대 귀속(F4 2단계): 세대를 결정하는 네 컬럼(status·attempt_count·claim_failure_count·예약 날짜)을 먼저 읽고,
 * 그 뒤 컬럼의 매핑이 실패하면 읽은 값이 seen 으로 실린다. 세대 컬럼을 읽지 못하면 seen 이 없다. ResultSet 목으로 시험한다(실제 DB 로는 매핑 실패를 만들기 어렵다).
 */
class AiWorkerRepositoryRowMappingTest {

    private static final UUID ID = UUID.randomUUID();
    private final AiWorkerRepository repo = new AiWorkerRepository(mock(JdbcClient.class));

    private static ResultSet baseRow() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("id", UUID.class)).thenReturn(ID);
        when(rs.getString("status")).thenReturn("QUEUED");
        when(rs.getInt("attempt_count")).thenReturn(0);
        when(rs.getInt("claim_failure_count")).thenReturn(2);
        when(rs.getObject("reserved_budget_date", LocalDate.class)).thenReturn(LocalDate.of(2026, 11, 11));
        when(rs.getObject("trigger_comment_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(rs.getObject("agent_id", UUID.class)).thenReturn(UUID.randomUUID());
        return rs;
    }

    @Test
    @DisplayName("정상 행은 JobRow 가 되고 seen() 이 세대 네 값을 담는다")
    void happyRow() throws SQLException {
        JobRow row = repo.row(baseRow(), 0);
        assertThat(row.seen()).isEqualTo(new ClaimSeen("QUEUED", 0, 2, LocalDate.of(2026, 11, 11)));
    }

    @Test
    @DisplayName("세대 네 컬럼은 읽혔는데 그 뒤 컬럼 매핑이 실패하면 RowMappingException 이 id 와 seen 을 가진다")
    void laterColumnFailureCarriesSeen() throws SQLException {
        ResultSet rs = baseRow();
        when(rs.getObject("agent_id", UUID.class)).thenThrow(new SQLException("bad uuid", "22P02"));
        assertThatThrownBy(() -> repo.row(rs, 0)).isInstanceOfSatisfying(RowMappingException.class, e -> {
            assertThat(e.jobId()).isEqualTo(ID);
            assertThat(e.seen()).isEqualTo(new ClaimSeen("QUEUED", 0, 2, LocalDate.of(2026, 11, 11)));
        });
    }

    @Test
    @DisplayName("세대 컬럼 하나라도 읽지 못하면 seen 은 null — 현재 행이 pick 가능해도 횟수를 올릴 근거가 없다")
    void generationColumnFailureHasNoSeen() throws SQLException {
        for (String column : new String[] {"status", "attempt_count", "claim_failure_count", "reserved_budget_date"}) {
            ResultSet rs = baseRow();
            switch (column) {
                case "status" -> when(rs.getString("status")).thenThrow(new SQLException("x", "22P02"));
                case "attempt_count" -> when(rs.getInt("attempt_count")).thenThrow(new SQLException("x", "22P02"));
                case "claim_failure_count" -> when(rs.getInt("claim_failure_count")).thenThrow(new SQLException("x", "22P02"));
                default -> when(rs.getObject("reserved_budget_date", LocalDate.class)).thenThrow(new SQLException("x", "22007"));
            }
            assertThatThrownBy(() -> repo.row(rs, 0)).as(column).isInstanceOfSatisfying(RowMappingException.class, e -> {
                assertThat(e.jobId()).isEqualTo(ID);
                assertThat(e.seen()).as(column).isNull();
            });
        }
    }

    @Test
    @DisplayName("id 자체를 읽지 못하면 RowMappingException 이 아니라 원 예외가 나가 PICK 단계(식별 불가)가 된다")
    void idFailureIsNotMappingException() throws SQLException {
        ResultSet rs = baseRow();
        when(rs.getObject("id", UUID.class)).thenThrow(new SQLException("x", "22P02"));
        assertThatThrownBy(() -> repo.row(rs, 0)).isInstanceOf(SQLException.class);
    }
}
