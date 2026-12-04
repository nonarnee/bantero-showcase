package com.bantero.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.Set;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.postgresql.util.PSQLException;

/** PostgreSQL 제약 위반을 SQLState 와 제약 이름으로 단언한다. 엉뚱한 제약에 걸려 통과하는 거짓 양성을 막는다. */
public final class ConstraintAssertions {

    public static final String FOREIGN_KEY_VIOLATION = "23503";
    public static final String UNIQUE_VIOLATION = "23505";
    public static final String CHECK_VIOLATION = "23514";

    private ConstraintAssertions() {}

    public static void assertViolation(String sqlState, String constraint, ThrowingCallable action) {
        assertViolationAnyOf(sqlState, Set.of(constraint), action);
    }

    public static void assertViolationAnyOf(String sqlState, Set<String> constraints, ThrowingCallable action) {
        Throwable thrown = catchThrowable(action);
        assertThat(thrown).as("제약 %s 위반이 발생해야 한다", constraints).isNotNull();
        PSQLException pg = postgresCause(thrown);
        // PSQLException 은 Iterable<Throwable> 이기도 해서 assertThat 오버로드가 모호하므로 Throwable 로 단언한다.
        assertThat((Throwable) pg).as("원인에 PostgreSQL 예외가 있어야 한다: %s", thrown).isNotNull();
        assertThat(pg.getSQLState()).as("SQLState (%s)", pg.getMessage()).isEqualTo(sqlState);
        assertThat(pg.getServerErrorMessage().getConstraint()).as("위반된 제약 이름 (%s)", pg.getMessage()).isIn(constraints);
    }

    /** 위반 없이 통과해야 하는 양성 대조. 예외가 나면 그대로 실패한다. */
    public static void assertAccepted(ThrowingCallable action) {
        assertThat(catchThrowable(action)).as("제약을 위반하지 않는 입력은 통과해야 한다").isNull();
    }

    private static PSQLException postgresCause(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof PSQLException pg) {
                return pg;
            }
            if (c.getCause() == c) {
                break;
            }
        }
        return null;
    }
}
