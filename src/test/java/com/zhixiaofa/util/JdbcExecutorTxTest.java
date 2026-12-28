package com.zhixiaofa.util;

import com.zhixiaofa.exception.DaoException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * JdbcExecutor.inTransaction 事务语义测试：
 * 运行时异常（DAO 的 DaoException / 业务异常）也必须回滚，不能半提交。
 */
@DisplayName("JdbcExecutor 事务回滚测试")
class JdbcExecutorTxTest {

    @Test
    @DisplayName("事务体正常：提交一次，不回滚，并恢复 autoCommit")
    void commitsOnSuccess() throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        try (MockedStatic<DBUtil> db = mockStatic(DBUtil.class)) {
            db.when(DBUtil::getConnection).thenReturn(conn);
            String r = JdbcExecutor.inTransaction(c -> "ok");
            assertEquals("ok", r);
        }
        verify(conn).setAutoCommit(false);
        verify(conn).commit();
        verify(conn, never()).rollback();
        verify(conn).setAutoCommit(true);
        verify(conn).close();
    }

    @Test
    @DisplayName("事务体抛 SQLException：回滚并包装为 DaoException")
    void rollsBackOnSqlException() throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        try (MockedStatic<DBUtil> db = mockStatic(DBUtil.class)) {
            db.when(DBUtil::getConnection).thenReturn(conn);
            assertThrows(DaoException.class, () -> JdbcExecutor.inTransaction(c -> {
                throw new SQLException("boom");
            }));
        }
        verify(conn).rollback();
        verify(conn, never()).commit();
    }

    @Test
    @DisplayName("事务体抛运行时异常（DaoException / 业务异常）：必须回滚，且原异常抛出")
    void rollsBackOnRuntimeException() throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        try (MockedStatic<DBUtil> db = mockStatic(DBUtil.class)) {
            db.when(DBUtil::getConnection).thenReturn(conn);
            // DaoException（原 bug：catch 只接 SQLException → 不回滚，finally setAutoCommit(true) 半提交）
            assertThrows(DaoException.class, () -> JdbcExecutor.inTransaction(c -> {
                throw new DaoException("某条风险点超长");
            }));
            verify(conn).rollback();
            verify(conn, never()).commit();

            // 业务运行时异常同样要回滚且原样抛出
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> JdbcExecutor.inTransaction(c -> {
                        throw new IllegalArgumentException("业务校验失败");
                    }));
            assertEquals("业务校验失败", ex.getMessage());
            verify(conn, times(2)).rollback();
            verify(conn, never()).commit();
        }
    }
}
