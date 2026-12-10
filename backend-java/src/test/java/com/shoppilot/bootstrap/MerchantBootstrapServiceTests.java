package com.shoppilot.bootstrap;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shoppilot.backend.entity.Merchant;
import com.shoppilot.backend.entity.SysUser;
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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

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

    private static BootstrapRequest validRequest() {
        return new BootstrapRequest(
                "qiang-shop", "强A的店铺",
                "Qiang", "强A", "Merchant!StrongPass#2026",
                "Shop-Root", "Shop管理员", "SystemRoot!StrongPass#2026"
        );
    }

    @Test
    void createsAllThreeEntitiesAtomicallyWithDistinctPasswordsAndRedactedLogs() {
        BootstrapRequest request = validRequest();
        List<SysUserMapper.NewUser> insertedUsers = new ArrayList<>();

        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(0L);
        when(merchantMapper.insert(any())).thenAnswer(invocation -> {
            MerchantMapper.NewMerchant m = invocation.getArgument(0);
            m.setId(10L);
            return 1;
        });
        when(sysUserMapper.insert(any())).thenAnswer(invocation -> {
            SysUserMapper.NewUser u = invocation.getArgument(0);
            insertedUsers.add(u);
            u.setId(insertedUsers.size() == 1 ? 20L : 21L);
            return 1;
        });
        when(merchantMapper.findById(10L)).thenReturn(
                new Merchant(10L, "qiang-shop", "强A的店铺", "ACTIVE", Instant.EPOCH, Instant.EPOCH));
        when(sysUserMapper.findByUsername("qiang")).thenAnswer(invocation -> new SysUser(
                20L, 10L, "qiang", insertedUsers.get(0).getPasswordHash(), "强A",
                "MERCHANT_ADMIN", "ACTIVE", "ACTIVE"));
        when(sysUserMapper.findByUsername("shop-root")).thenAnswer(invocation -> new SysUser(
                21L, null, "shop-root", insertedUsers.get(1).getPasswordHash(), "Shop管理员",
                "SYSTEM_ADMIN", "ACTIVE", null));

        BootstrapResult result = service.bootstrap(request);

        assertThat(result.merchantId()).isEqualTo(10L);
        assertThat(result.merchantCode()).isEqualTo("qiang-shop");
        assertThat(result.merchantStatus()).isEqualTo("ACTIVE");
        assertThat(result.merchantAdminUserId()).isEqualTo(20L);
        assertThat(result.merchantAdminUsername()).isEqualTo("qiang");
        assertThat(result.merchantAdminRole()).isEqualTo("MERCHANT_ADMIN");
        assertThat(result.merchantAdminStatus()).isEqualTo("ACTIVE");
        assertThat(result.systemAdminUserId()).isEqualTo(21L);
        assertThat(result.systemAdminUsername()).isEqualTo("shop-root");
        assertThat(result.systemAdminRole()).isEqualTo("SYSTEM_ADMIN");
        assertThat(result.systemAdminStatus()).isEqualTo("ACTIVE");

        assertThat(insertedUsers).hasSize(2);
        SysUserMapper.NewUser merchantAdmin = insertedUsers.get(0);
        SysUserMapper.NewUser systemAdmin = insertedUsers.get(1);
        assertThat(merchantAdmin.getMerchantId()).isEqualTo(10L);
        assertThat(merchantAdmin.getRole()).isEqualTo("MERCHANT_ADMIN");
        assertThat(systemAdmin.getMerchantId()).isNull();
        assertThat(systemAdmin.getRole()).isEqualTo("SYSTEM_ADMIN");

        assertThat(merchantAdmin.getPasswordHash()).startsWith("$2a$12$");
        assertThat(systemAdmin.getPasswordHash()).startsWith("$2a$12$");
        assertThat(merchantAdmin.getPasswordHash()).isNotEqualTo(systemAdmin.getPasswordHash());
        assertThat(passwordEncoder.matches(request.merchantAdminRawPassword(), merchantAdmin.getPasswordHash())).isTrue();
        assertThat(passwordEncoder.matches(request.systemAdminRawPassword(), systemAdmin.getPasswordHash())).isTrue();
        assertThat(passwordEncoder.matches(request.merchantAdminRawPassword(), systemAdmin.getPasswordHash())).isFalse();

        // 严格顺序：获取锁 → 开启事务 → 检空 → 写商家 → 写双管理员 → 事务内回查校验 → 提交 → 释放锁。
        InOrder order = inOrder(lockManager, transactionManager, merchantMapper, sysUserMapper, lockHandle);
        order.verify(lockManager).acquire(0);
        order.verify(transactionManager).getTransaction(any());
        order.verify(merchantMapper).countAll();
        order.verify(sysUserMapper).countAll();
        order.verify(merchantMapper).insert(any());
        order.verify(sysUserMapper, times(2)).insert(any());
        order.verify(merchantMapper).findById(10L);
        order.verify(sysUserMapper).findByUsername("qiang");
        order.verify(sysUserMapper).findByUsername("shop-root");
        order.verify(transactionManager).commit(txStatus);
        order.verify(lockHandle).close();

        // 日志零明文密码、零哈希。
        for (ILoggingEvent event : logAppender.list) {
            String message = event.getFormattedMessage();
            assertThat(message).doesNotContain(request.merchantAdminRawPassword());
            assertThat(message).doesNotContain(request.systemAdminRawPassword());
            assertThat(message).doesNotContain(merchantAdmin.getPasswordHash());
            assertThat(message).doesNotContain(systemAdmin.getPasswordHash());
            assertThat(message).doesNotContain("$2a$");
            assertThat(message).doesNotContain("$2b$");
        }
    }

    @Test
    void refusesWhenMerchantTableNotEmptyAndReleasesLockAfterRollback() {
        when(merchantMapper.countAll()).thenReturn(1L);

        assertThatThrownBy(() -> service.bootstrap(validRequest()))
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

        assertThatThrownBy(() -> service.bootstrap(validRequest()))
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
    void rollsBackTransactionWhenMerchantInsertFails() {
        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(0L);
        when(merchantMapper.insert(any())).thenThrow(new DuplicateKeyException("Duplicate entry for key 'merchant.uk_merchant_code'"));

        assertThatThrownBy(() -> service.bootstrap(validRequest()))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_MERCHANT_CODE);

        verify(sysUserMapper, never()).insert(any());
        InOrder order = inOrder(transactionManager, lockHandle);
        order.verify(transactionManager).rollback(txStatus);
        order.verify(lockHandle).close();
    }

    @Test
    void rollsBackTransactionWhenMerchantAdminInsertFails() {
        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(0L);
        when(merchantMapper.insert(any())).thenAnswer(invocation -> {
            MerchantMapper.NewMerchant m = invocation.getArgument(0);
            m.setId(10L);
            return 1;
        });
        when(sysUserMapper.insert(any())).thenThrow(new DuplicateKeyException("Duplicate entry for key 'sys_user.uk_user_username'"));

        assertThatThrownBy(() -> service.bootstrap(validRequest()))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_USERNAME);

        InOrder order = inOrder(transactionManager, lockHandle);
        order.verify(transactionManager).rollback(txStatus);
        order.verify(lockHandle).close();
    }

    @Test
    void rollsBackTransactionWhenSystemAdminInsertFails() {
        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(0L);
        when(merchantMapper.insert(any())).thenAnswer(invocation -> {
            MerchantMapper.NewMerchant m = invocation.getArgument(0);
            m.setId(10L);
            return 1;
        });
        when(sysUserMapper.insert(any()))
                .thenAnswer(invocation -> {
                    SysUserMapper.NewUser u = invocation.getArgument(0);
                    u.setId(20L);
                    return 1;
                })
                .thenThrow(new DuplicateKeyException("Duplicate entry for key 'sys_user.uk_user_username'"));

        assertThatThrownBy(() -> service.bootstrap(validRequest()))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_USERNAME);

        InOrder order = inOrder(transactionManager, lockHandle);
        order.verify(transactionManager).rollback(txStatus);
        order.verify(lockHandle).close();
    }

    @Test
    void rollsBackTransactionWhenPostInsertVerificationFails() {
        when(merchantMapper.countAll()).thenReturn(0L);
        when(sysUserMapper.countAll()).thenReturn(0L);
        when(merchantMapper.insert(any())).thenAnswer(invocation -> {
            MerchantMapper.NewMerchant m = invocation.getArgument(0);
            m.setId(10L);
            return 1;
        });
        when(sysUserMapper.insert(any())).thenAnswer(invocation -> {
            SysUserMapper.NewUser u = invocation.getArgument(0);
            u.setId(u.getMerchantId() != null ? 20L : 21L);
            return 1;
        });
        when(merchantMapper.findById(10L)).thenReturn(
                new Merchant(10L, "qiang-shop", "强A的店铺", "ACTIVE", Instant.EPOCH, Instant.EPOCH));
        when(sysUserMapper.findByUsername("qiang")).thenReturn(new SysUser(
                20L, 10L, "qiang", "$2a$12$stub", "强A", "MERCHANT_ADMIN", "ACTIVE", "ACTIVE"));
        // 模拟回查 SYSTEM_ADMIN 异常缺失
        when(sysUserMapper.findByUsername("shop-root")).thenReturn(null);

        assertThatThrownBy(() -> service.bootstrap(validRequest()))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.PERSISTENCE_FAILED);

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
        try (BootstrapLockManager.LockHandle ignored = manager.acquire(0)) {
            verify(dataSource, times(1)).getConnection();
            verify(conn, never()).close();
        }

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
