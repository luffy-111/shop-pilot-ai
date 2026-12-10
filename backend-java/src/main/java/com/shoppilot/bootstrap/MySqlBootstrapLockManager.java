package com.shoppilot.bootstrap;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 MySQL 连接级命名锁（GET_LOCK / RELEASE_LOCK）的初始化互斥锁实现。
 * <p>
 * 必须独占一条专用 JDBC Connection：在同一条物理连接上获取锁、在持有期间由业务事务完成提交或回滚，
 * 最后在同一条物理连接上执行 RELEASE_LOCK 并关闭连接，避免连接池复用不同物理连接导致锁提前失效或泄漏。
 */
public class MySqlBootstrapLockManager implements BootstrapLockManager {
    private static final Logger log = LoggerFactory.getLogger(MySqlBootstrapLockManager.class);
    private static final String LOCK_PREFIX = "shoppilot:bootstrap:";
    private static final int MYSQL_MAX_LOCK_NAME_LENGTH = 64;

    private final DataSource dataSource;

    public MySqlBootstrapLockManager(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public LockHandle acquire(int timeoutSeconds) {
        if (timeoutSeconds < 0) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "初始化锁超时秒数不能为负数");
        }

        Connection lockConnection = null;
        boolean lockAcquired = false;
        try {
            lockConnection = dataSource.getConnection();
            verifyUtcSession(lockConnection);
            String databaseName = queryCurrentDatabase(lockConnection);
            String lockName = buildLockName(databaseName);

            Integer lockResult = executeGetLock(lockConnection, lockName, timeoutSeconds);
            if (Integer.valueOf(1).equals(lockResult)) {
                lockAcquired = true;
                log.info("已获取 MySQL 初始化命名锁：lockName={}", lockName);
                return new DedicatedConnectionLockHandle(dataSource, lockConnection, lockName);
            }

            if (Integer.valueOf(0).equals(lockResult)) {
                throw new BootstrapException(BootstrapErrorCode.CONCURRENT_BOOTSTRAP_IN_PROGRESS,
                        "检测到已有并发初始化进程持有锁，本次初始化已拒绝");
            }
            throw new BootstrapException(BootstrapErrorCode.LOCK_ERROR,
                    "无法获取 MySQL 初始化命名锁，已中止初始化");
        } catch (BootstrapException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new BootstrapException(BootstrapErrorCode.LOCK_ERROR,
                    "获取 MySQL 初始化命名锁时数据库异常，已中止初始化", ex);
        } finally {
            if (!lockAcquired) {
                closeQuietly(lockConnection);
            }
        }
    }

    static String buildLockName(String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            throw new BootstrapException(BootstrapErrorCode.LOCK_ERROR, "无法确认当前目标数据库名称");
        }
        String candidate = LOCK_PREFIX + databaseName;
        if (candidate.length() <= MYSQL_MAX_LOCK_NAME_LENGTH) {
            return candidate;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(databaseName.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest);
            return LOCK_PREFIX + hex.substring(0, MYSQL_MAX_LOCK_NAME_LENGTH - LOCK_PREFIX.length());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", ex);
        }
    }

    private static void verifyUtcSession(Connection connection) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT @@session.time_zone");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next() || !"+00:00".equals(rs.getString(1))) {
                throw new BootstrapException(BootstrapErrorCode.LOCK_ERROR,
                        "数据库连接会话时区不是 +00:00（UTC），已拒绝初始化");
            }
        }
    }

    private static String queryCurrentDatabase(Connection connection) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT DATABASE()");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            return rs.getString(1);
        }
    }

    private static Integer executeGetLock(Connection connection, String lockName, int timeoutSeconds)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            ps.setString(1, lockName);
            ps.setInt(2, timeoutSeconds);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                int value = rs.getInt(1);
                return rs.wasNull() ? null : value;
            }
        }
    }

    private static void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ex) {
            log.warn("关闭初始化锁专用连接时出现异常: {}", ex.getMessage());
        }
    }

    private static final class DedicatedConnectionLockHandle implements LockHandle {
        private final DataSource dataSource;
        private final Connection connection;
        private final String lockName;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private DedicatedConnectionLockHandle(DataSource dataSource, Connection connection, String lockName) {
            this.dataSource = dataSource;
            this.connection = connection;
            this.lockName = lockName;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            boolean releasedCleanly = false;
            try {
                try (PreparedStatement ps = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    ps.setString(1, lockName);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            int released = rs.getInt(1);
                            if (rs.wasNull() || released != 1) {
                                log.warn("释放 MySQL 初始化命名锁返回非预期结果，将驱逐物理连接: lockName={}, released={}",
                                        lockName, rs.wasNull() ? "null" : released);
                            } else {
                                releasedCleanly = true;
                                log.info("已释放 MySQL 初始化命名锁：lockName={}", lockName);
                            }
                        }
                    }
                }
            } catch (SQLException ex) {
                // 若 RELEASE_LOCK 异常，驱逐物理连接以促使 MySQL 服务端立即回收连接级命名锁，且不覆盖主异常。
                log.warn("释放 MySQL 初始化命名锁失败，将驱逐物理连接回收锁: lockName={}, error={}",
                        lockName, ex.getMessage());
            } finally {
                if (!releasedCleanly && dataSource instanceof HikariDataSource hikari) {
                    try {
                        hikari.evictConnection(connection);
                    } catch (RuntimeException ex) {
                        log.warn("驱逐初始化锁物理连接时出现异常: {}", ex.getMessage());
                    }
                }
                closeQuietly(connection);
            }
        }
    }
}
