package com.shoppilot.bootstrap;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shoppilot.backend.mapper.MerchantMapper;
import com.shoppilot.backend.mapper.SysUserMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class MerchantBootstrapServiceTests {
    private MerchantMapper merchantMapper;
    private SysUserMapper sysUserMapper;
    private PasswordEncoder passwordEncoder;
    private PlatformTransactionManager transactionManager;
    private TransactionStatus txStatus;
    private BootstrapLockManager lockManager;
    private BootstrapLockManager.LockHandle lockHandle;
    private MerchantBootstrapService service;
    private ListAppender<ILoggingEvent> logAppender;
    private Logger bootstrapLogger;

    @BeforeEach
    void setUp() {
        merchantMapper = mock(MerchantMapper.class);
        sysUserMapper = mock(SysUserMapper.class);
        passwordEncoder = new BCryptPasswordEncoder(12);
        transactionManager = mock(PlatformTransactionManager.class);
        txStatus = mock(TransactionStatus.class);
        lockManager = mock(BootstrapLockManager.class);
        lockHandle = mock(BootstrapLockManager.LockHandle.class);

        when(transactionManager.getTransaction(any())).thenReturn(txStatus);
        when(lockManager.acquire(anyInt())).thenReturn(lockHandle);

        service = new MerchantBootstrapService(
                merchantMapper, sysUserMapper, passwordEncoder, transactionManager, lockManager);

        bootstrapLogger = (Logger) LoggerFactory.getLogger("com.shoppilot.bootstrap");
        logAppender = new ListAppender<>();
        logAppender.start();
        bootstrapLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        bootstrapLogger.detachAppender(logAppender);
    }

    @Test
    void lockCoversEntireCommitAndLogsNeverContainPasswordOrHash() {
        String rawPassword = "MyVeryStrong!Password#2026";
        AtomicReference<String> capturedHash = new AtomicReference<>();

        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(0L);
        when(merchantMapper.insert(any())).thenAnswer(invocation -> {
            MerchantMapper.NewMerchant m = invocation.getArgument(0);
            m.setId(10L);
            return 1;
        });
        when(sysUserMapper.insert(any())).thenAnswer(invocation -> {
            SysUserMapper.NewUser u = invocation.getArgument(0);
            capturedHash.set(u.getPasswordHash());
            u.setId(20L);
            return 1;
        });

        BootstrapResult result = service.bootstrap(new BootstrapRequest(
                "PROD_M01", "生产旗舰店", "Admin_Prod", "主管理员", rawPassword));

        assertThat(result.merchantId()).isEqualTo(10L);
        assertThat(result.merchantCode()).isEqualTo("PROD_M01");
        assertThat(result.merchantStatus()).isEqualTo("ACTIVE");
        assertThat(result.userId()).isEqualTo(20L);
        assertThat(result.username()).isEqualTo("admin_prod");
        assertThat(result.role()).isEqualTo("MERCHANT_ADMIN");
        assertThat(result.userStatus()).isEqualTo("ACTIVE");
        assertThat(capturedHash.get()).startsWith("$2a$12$");
        assertThat(passwordEncoder.matches(rawPassword, capturedHash.get())).isTrue();

        // 严格验证顺序：先获取锁 → 开启事务 → 检空 → 写商家 → 写用户 → 事务提交 → 最后释放锁。
        InOrder order = inOrder(lockManager, transactionManager, merchantMapper, sysUserMapper, lockHandle);
        order.verify(lockManager).acquire(0);
        order.verify(transactionManager).getTransaction(any());
        order.verify(merchantMapper).countAll();
        order.verify(sysUserMapper).countAll();
        order.verify(merchantMapper).insert(any());
        order.verify(sysUserMapper).insert(any());
        order.verify(transactionManager).commit(txStatus);
        order.verify(lockHandle).close();

        // 验证任何日志事件均不含明文密码或 BCrypt 哈希。
        for (ILoggingEvent event : logAppender.list) {
            String message = event.getFormattedMessage();
            assertThat(message).doesNotContain(rawPassword);
            assertThat(message).doesNotContain(capturedHash.get());
            assertThat(message).doesNotContain("$2a$");
            assertThat(message).doesNotContain("$2b$");
        }
    }

    @Test
    void refusesWhenMerchantTableNotEmptyAndReleasesLockAfterRollback() {
        when(merchantMapper.countAll()).thenReturn(1L);

        assertThatThrownBy(() -> service.bootstrap(new BootstrapRequest(
                "PROD_M01", "生产旗舰店", "Admin_Prod", "主管理员", "MyVeryStrong!Password#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.MERCHANT_ALREADY_EXISTS);

        verify(merchantMapper, never()).insert(any());
        verify(sysUserMapper, never()).insert(any());
        InOrder order = inOrder(transactionManager, lockHandle);
        order.verify(transactionManager).rollback(txStatus);
        order.verify(lockHandle).close();
    }

    @Test
    void refusesWhenUserTableNotEmptyAndReleasesLockAfterRollback() {
        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(1L);

        assertThatThrownBy(() -> service.bootstrap(new BootstrapRequest(
                "PROD_M01", "生产旗舰店", "Admin_Prod", "主管理员", "MyVeryStrong!Password#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.USER_ALREADY_EXISTS);

        verify(merchantMapper, never()).insert(any());
        verify(sysUserMapper, never()).insert(any());
        InOrder order = inOrder(transactionManager, lockHandle);
        order.verify(transactionManager).rollback(txStatus);
        order.verify(lockHandle).close();
    }

    @Test
    void rollsBackTransactionWhenUserInsertFails() {
        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(0L);
        when(merchantMapper.insert(any())).thenAnswer(invocation -> {
            MerchantMapper.NewMerchant m = invocation.getArgument(0);
            m.setId(10L);
            return 1;
        });
        when(sysUserMapper.insert(any())).thenThrow(new DuplicateKeyException("Duplicate entry for key 'sys_user.uk_user_username'"));

        assertThatThrownBy(() -> service.bootstrap(new BootstrapRequest(
                "PROD_M01", "生产旗舰店", "Admin_Prod", "主管理员", "MyVeryStrong!Password#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_USERNAME);

        InOrder order = inOrder(transactionManager, lockHandle);
        order.verify(transactionManager).rollback(txStatus);
        order.verify(lockHandle).close();
    }

    @Test
    void rollsBackTransactionWhenMerchantInsertFails() {
        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(0L);
        when(merchantMapper.insert(any())).thenThrow(new DuplicateKeyException("Duplicate entry for key 'merchant.uk_merchant_code'"));

        assertThatThrownBy(() -> service.bootstrap(new BootstrapRequest(
                "PROD_M01", "生产旗舰店", "Admin_Prod", "主管理员", "MyVeryStrong!Password#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_MERCHANT_CODE);

        verify(sysUserMapper, never()).insert(any());
        InOrder order = inOrder(transactionManager, lockHandle);
        order.verify(transactionManager).rollback(txStatus);
        order.verify(lockHandle).close();
    }

    @Test
    void mysqlLockManagerAcquiresAndReleasesOnExactSameDedicatedConnection() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        PreparedStatement tzPs = mock(PreparedStatement.class);
        ResultSet tzRs = mock(ResultSet.class);
        PreparedStatement dbPs = mock(PreparedStatement.class);
        ResultSet dbRs = mock(ResultSet.class);
        PreparedStatement getLockPs = mock(PreparedStatement.class);
        ResultSet getLockRs = mock(ResultSet.class);
        PreparedStatement releaseLockPs = mock(PreparedStatement.class);
        ResultSet releaseLockRs = mock(ResultSet.class);

        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement("SELECT @@session.time_zone")).thenReturn(tzPs);
        when(tzPs.executeQuery()).thenReturn(tzRs);
        when(tzRs.next()).thenReturn(true);
        when(tzRs.getString(1)).thenReturn("+00:00");

        when(conn.prepareStatement("SELECT DATABASE()")).thenReturn(dbPs);
        when(dbPs.executeQuery()).thenReturn(dbRs);
        when(dbRs.next()).thenReturn(true);
        when(dbRs.getString(1)).thenReturn("shop_pilot");

        when(conn.prepareStatement("SELECT GET_LOCK(?, ?)")).thenReturn(getLockPs);
        when(getLockPs.executeQuery()).thenReturn(getLockRs);
        when(getLockRs.next()).thenReturn(true);
        when(getLockRs.getInt(1)).thenReturn(1);
        when(getLockRs.wasNull()).thenReturn(false);

        when(conn.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(releaseLockPs);
        when(releaseLockPs.executeQuery()).thenReturn(releaseLockRs);
        when(releaseLockRs.next()).thenReturn(true);
        when(releaseLockRs.getInt(1)).thenReturn(1);
        when(releaseLockRs.wasNull()).thenReturn(false);

        MySqlBootstrapLockManager manager = new MySqlBootstrapLockManager(dataSource);
        try (BootstrapLockManager.LockHandle handle = manager.acquire(0)) {
            verify(dataSource, times(1)).getConnection();
            verify(conn, never()).close();
        }

        // 只获取过一次物理连接，GET_LOCK 与 RELEASE_LOCK 在同一连接上执行，释放后再关闭连接。
        verify(dataSource, times(1)).getConnection();
        InOrder order = inOrder(conn, getLockPs, releaseLockPs);
        order.verify(conn).prepareStatement("SELECT GET_LOCK(?, ?)");
        order.verify(getLockPs).executeQuery();
        order.verify(conn).prepareStatement("SELECT RELEASE_LOCK(?)");
        order.verify(releaseLockPs).executeQuery();
        order.verify(conn).close();
    }

    @Test
    void mysqlLockManagerClosesDedicatedConnectionWhenSessionTimezoneIsNotUtc() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        PreparedStatement tzPs = mock(PreparedStatement.class);
        ResultSet tzRs = mock(ResultSet.class);

        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement("SELECT @@session.time_zone")).thenReturn(tzPs);
        when(tzPs.executeQuery()).thenReturn(tzRs);
        when(tzRs.next()).thenReturn(true);
        when(tzRs.getString(1)).thenReturn("SYSTEM");

        MySqlBootstrapLockManager manager = new MySqlBootstrapLockManager(dataSource);
        assertThatThrownBy(() -> manager.acquire(0))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.LOCK_ERROR);

        verify(conn, times(1)).close();
    }

    @Test
    void mysqlLockManagerEvictsHikariConnectionWhenReleaseLockFails() throws Exception {
        HikariDataSource dataSource = mock(HikariDataSource.class);
        Connection conn = mock(Connection.class);
        PreparedStatement tzPs = mock(PreparedStatement.class);
        ResultSet tzRs = mock(ResultSet.class);
        PreparedStatement dbPs = mock(PreparedStatement.class);
        ResultSet dbRs = mock(ResultSet.class);
        PreparedStatement getLockPs = mock(PreparedStatement.class);
        ResultSet getLockRs = mock(ResultSet.class);
        PreparedStatement releaseLockPs = mock(PreparedStatement.class);

        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement("SELECT @@session.time_zone")).thenReturn(tzPs);
        when(tzPs.executeQuery()).thenReturn(tzRs);
        when(tzRs.next()).thenReturn(true);
        when(tzRs.getString(1)).thenReturn("+00:00");

        when(conn.prepareStatement("SELECT DATABASE()")).thenReturn(dbPs);
        when(dbPs.executeQuery()).thenReturn(dbRs);
        when(dbRs.next()).thenReturn(true);
        when(dbRs.getString(1)).thenReturn("shop_pilot_auth_test");

        when(conn.prepareStatement("SELECT GET_LOCK(?, ?)")).thenReturn(getLockPs);
        when(getLockPs.executeQuery()).thenReturn(getLockRs);
        when(getLockRs.next()).thenReturn(true);
        when(getLockRs.getInt(1)).thenReturn(1);
        when(getLockRs.wasNull()).thenReturn(false);

        when(conn.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(releaseLockPs);
        when(releaseLockPs.executeQuery()).thenThrow(new SQLException("simulated release failure"));

        MySqlBootstrapLockManager manager = new MySqlBootstrapLockManager(dataSource);
        try (BootstrapLockManager.LockHandle ignored = manager.acquire(0)) {
            // 持有锁期间正常执行
        }

        verify(dataSource, times(1)).evictConnection(conn);
        verify(conn, times(1)).close();
    }
}
