package com.shoppilot.bootstrap;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shoppilot.backend.entity.Merchant;
import com.shoppilot.backend.entity.SysUser;
import com.shoppilot.backend.mapper.MerchantMapper;
import com.shoppilot.backend.mapper.SysUserMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * 仅在已批准的专用测试 MySQL 8.0 库（shop_pilot_auth_test）执行的双管理员初始化真实集成测试。
 * 验证独立最小 Spring 上下文、MySQL 连接级命名锁、三实体原子事务回滚、唯一约束与日志脱敏。
 */
@ActiveProfiles("auth-integration")
@SpringBootTest(classes = MerchantBootstrapApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class AuthBootstrapIT {
    private static final String REQUIRED_TEST_DB = "shop_pilot_auth_test";
    private static final String TEST_DB_HOST = envOrDefault("AUTH_TEST_DB_HOST", "192.168.82.100");
    private static final String TEST_DB_PORT = envOrDefault("AUTH_TEST_DB_PORT", "3306");
    private static final String TEST_DB_USERNAME = envOrDefault("AUTH_TEST_DB_USERNAME", "shop_pilot_auth_test");
    private static final String TEST_DB_URL = "jdbc:mysql://" + TEST_DB_HOST + ":" + TEST_DB_PORT + "/"
            + REQUIRED_TEST_DB + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000";

    @Autowired
    ApplicationContext applicationContext;
    @Autowired
    DataSource dataSource;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PasswordEncoder passwordEncoder;
    @Autowired
    MerchantBootstrapService bootstrapService;
    @MockitoSpyBean
    MerchantMapper merchantMapper;
    @MockitoSpyBean
    SysUserMapper sysUserMapper;

    private final List<Long> createdUserIds = new ArrayList<>();
    private final List<Long> createdMerchantIds = new ArrayList<>();

    private static String envOrDefault(String key, String defaultValue) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? defaultValue : value.trim();
    }

    @DynamicPropertySource
    static void pinDedicatedTestDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> TEST_DB_URL);
        registry.add("spring.datasource.username", () -> TEST_DB_USERNAME);
        registry.add("spring.datasource.password", () -> {
            String pwd = System.getenv("AUTH_TEST_DB_PASSWORD");
            if (pwd == null || pwd.isEmpty()) {
                throw new IllegalStateException("AUTH_TEST_DB_PASSWORD 未设置，无法运行专用测试库集成测试");
            }
            return pwd;
        });
    }

    @BeforeAll
    static void verifyIsolatedTestTarget(@Autowired JdbcTemplate jdbc, @Autowired HikariDataSource ds) {
        // 严格锁死数据库名为 shop_pilot_auth_test 且要求 MySQL 8.0，禁止连接生产库 shop_pilot。
        assertThat(ds.getJdbcUrl()).contains("/" + REQUIRED_TEST_DB + "?");
        assertThat(ds.getUsername()).isEqualTo(TEST_DB_USERNAME);
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(REQUIRED_TEST_DB);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class))
                .as("集成测试必须运行在真实 MySQL 8.0 环境").startsWith("8.0.");
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)).startsWith(TEST_DB_USERNAME + "@");
        assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class))
                .as("测试前专用测试库 merchant 表必须为空").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class))
                .as("测试前专用测试库 sys_user 表必须为空").isZero();
    }

    @AfterEach
    void cleanOwnedRows() {
        reset(merchantMapper, sysUserMapper);
        for (Long userId : createdUserIds) {
            jdbc.update("DELETE FROM sys_user WHERE id = ?", userId);
        }
        createdUserIds.clear();
        for (Long merchantId : createdMerchantIds) {
            jdbc.update("DELETE FROM merchant WHERE id = ?", merchantId);
        }
        createdMerchantIds.clear();
        jdbc.update("DELETE FROM sys_user WHERE username LIKE 'bs_it_%'");
        jdbc.update("DELETE FROM merchant WHERE merchant_code LIKE 'BS_IT_%'");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
    }

    @AfterAll
    static void verifyBaselineRestored(@Autowired JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
    }

    private void track(BootstrapResult result) {
        createdUserIds.add(result.merchantAdminUserId());
        createdUserIds.add(result.systemAdminUserId());
        createdMerchantIds.add(result.merchantId());
    }

    @Test
    void minimalSpringContextExcludesWebRedisAndAgentRuntime() {
        assertThat(applicationContext.getBeanNamesForType(MerchantBootstrapService.class)).hasSize(1);
        assertThat(applicationContext.getBeanNamesForType(BootstrapLockManager.class)).hasSize(1);
        assertThat(applicationContext.containsBean("authController")).isFalse();
        assertThat(applicationContext.containsBean("agentExecutionRuntime")).isFalse();
        assertThat(applicationContext.containsBean("executionRecoveryLifecycle")).isFalse();
        assertThat(applicationContext.containsBean("stringRedisTemplate")).isFalse();
        assertThat(applicationContext.containsBean("loginAuthFilter")).isFalse();
        assertThat(applicationContext.getEnvironment().getProperty("local.server.port")).isNull();
    }

    @Test
    void bootstrapsMerchantMerchantAdminAndSystemAdminAtomicallyWithDistinctBcrypt12AndRedactedLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger("com.shoppilot.bootstrap");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        String merchantPw = "MerchAdmin!RealMySql#2026";
        String systemPw = "SystemRoot!RealMySql#2026";
        try {
            BootstrapResult result = bootstrapService.bootstrap(new BootstrapRequest(
                    "BS_IT_M01", "生产测试旗舰店",
                    "BS_IT_Qiang", "强A", merchantPw,
                    "BS_IT_Shop-Root", "Shop管理员", systemPw));
            track(result);

            assertThat(result.merchantId()).isPositive();
            assertThat(result.merchantCode()).isEqualTo("BS_IT_M01");
            assertThat(result.merchantStatus()).isEqualTo("ACTIVE");
            assertThat(result.merchantAdminUserId()).isPositive();
            assertThat(result.merchantAdminUsername()).isEqualTo("bs_it_qiang");
            assertThat(result.merchantAdminRole()).isEqualTo("MERCHANT_ADMIN");
            assertThat(result.systemAdminUserId()).isPositive();
            assertThat(result.systemAdminUsername()).isEqualTo("bs_it_shop-root");
            assertThat(result.systemAdminRole()).isEqualTo("SYSTEM_ADMIN");

            Merchant dbMerchant = merchantMapper.findById(result.merchantId());
            assertThat(dbMerchant).isNotNull();
            assertThat(dbMerchant.merchantCode()).isEqualTo("BS_IT_M01");
            assertThat(dbMerchant.status()).isEqualTo("ACTIVE");

            SysUser dbMerchantAdmin = sysUserMapper.findByUsername("bs_it_qiang");
            assertThat(dbMerchantAdmin).isNotNull();
            assertThat(dbMerchantAdmin.id()).isEqualTo(result.merchantAdminUserId());
            assertThat(dbMerchantAdmin.merchantId()).isEqualTo(result.merchantId());
            assertThat(dbMerchantAdmin.role()).isEqualTo("MERCHANT_ADMIN");
            assertThat(dbMerchantAdmin.status()).isEqualTo("ACTIVE");
            assertThat(dbMerchantAdmin.merchantStatus()).isEqualTo("ACTIVE");
            assertThat(dbMerchantAdmin.passwordHash()).startsWith("$2a$12$");
            assertThat(passwordEncoder.matches(merchantPw, dbMerchantAdmin.passwordHash())).isTrue();
            assertThat(passwordEncoder.matches(systemPw, dbMerchantAdmin.passwordHash())).isFalse();

            SysUser dbSystemAdmin = sysUserMapper.findByUsername("bs_it_shop-root");
            assertThat(dbSystemAdmin).isNotNull();
            assertThat(dbSystemAdmin.id()).isEqualTo(result.systemAdminUserId());
            assertThat(dbSystemAdmin.merchantId()).isNull();
            assertThat(dbSystemAdmin.role()).isEqualTo("SYSTEM_ADMIN");
            assertThat(dbSystemAdmin.status()).isEqualTo("ACTIVE");
            assertThat(dbSystemAdmin.passwordHash()).startsWith("$2a$12$");
            assertThat(passwordEncoder.matches(systemPw, dbSystemAdmin.passwordHash())).isTrue();
            assertThat(passwordEncoder.matches(merchantPw, dbSystemAdmin.passwordHash())).isFalse();
            assertThat(dbMerchantAdmin.passwordHash()).isNotEqualTo(dbSystemAdmin.passwordHash());

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(2L);

            for (ILoggingEvent event : appender.list) {
                String msg = event.getFormattedMessage();
                assertThat(msg).doesNotContain(merchantPw);
                assertThat(msg).doesNotContain(systemPw);
                assertThat(msg).doesNotContain(dbMerchantAdmin.passwordHash());
                assertThat(msg).doesNotContain(dbSystemAdmin.passwordHash());
                assertThat(msg).doesNotContain("$2a$");
            }
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void refusesSecondBootstrapAfterSuccessfulInitialization() {
        BootstrapResult first = bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_ONCE", "首次商家",
                "BS_IT_OnceAdm", "首任商户管理员", "OnceMerch!Pass#2026",
                "BS_IT_OnceRoot", "首任超级管理员", "OnceSys!Pass#2026"));
        track(first);

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_SECOND", "二次商家",
                "BS_IT_SecAdm", "二次商户管理员", "SecondMerch!Pass#2026",
                "BS_IT_SecRoot", "二次超级管理员", "SecondSys!Pass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.MERCHANT_ALREADY_EXISTS);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(2L);
    }

    @Test
    void refusesWhenMerchantAlreadyExists() {
        var existing = new MerchantMapper.NewMerchant("BS_IT_EXIST_M", "已有商家", "ACTIVE");
        merchantMapper.insert(existing);
        createdMerchantIds.add(existing.getId());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_NEW_M", "新商家",
                "BS_IT_NewAdm", "管理员", "ValidMerch!Pass#2026",
                "BS_IT_NewRoot", "超管", "ValidSys!Pass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.MERCHANT_ALREADY_EXISTS);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
    }

    @Test
    void refusesWhenUserAlreadyExistsEvenIfMerchantTableIsEmpty() {
        var systemAdmin = new SysUserMapper.NewUser(
                null, "bs_it_sysadmin", passwordEncoder.encode("SysAdmin!Pass#2026"),
                "系统管理员", "SYSTEM_ADMIN", "ACTIVE");
        sysUserMapper.insert(systemAdmin);
        createdUserIds.add(systemAdmin.getId());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_PARTIAL", "新商家",
                "BS_IT_NewAdm2", "管理员", "ValidMerch!Pass#2026",
                "BS_IT_NewRoot2", "超管", "ValidSys!Pass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.USER_ALREADY_EXISTS);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(1L);
    }

    @Test
    void rollsBackAllEntitiesWhenDuplicateMerchantAdminUsernameViolatesUniqueConstraint() {
        var existingUser = new SysUserMapper.NewUser(
                null, "bs_it_dup_user", passwordEncoder.encode("Existing!Pass#2026"),
                "既有系统管理员", "SYSTEM_ADMIN", "ACTIVE");
        sysUserMapper.insert(existingUser);
        createdUserIds.add(existingUser.getId());

        assertThatThrownBy(() -> bootstrapService.createWithoutEmptyTableGuardForTest(new BootstrapRequest(
                "BS_IT_ROLLBACK_M1", "应回滚商家一",
                "BS_IT_Dup_User", "冲突商户管理员", "ValidMerch!Pass#2026",
                "BS_IT_FreshRoot1", "新超管", "ValidSys!Pass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_USERNAME);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(1L);
    }

    @Test
    void rollsBackMerchantAndMerchantAdminWhenDuplicateSystemAdminUsernameViolatesUniqueConstraint() {
        var existingUser = new SysUserMapper.NewUser(
                null, "bs_it_dup_root", passwordEncoder.encode("Existing!Pass#2026"),
                "既有系统管理员", "SYSTEM_ADMIN", "ACTIVE");
        sysUserMapper.insert(existingUser);
        createdUserIds.add(existingUser.getId());

        // 第三条 INSERT（SYSTEM_ADMIN）冲突时，前两条（merchant 与 MERCHANT_ADMIN）必须整体回滚。
        assertThatThrownBy(() -> bootstrapService.createWithoutEmptyTableGuardForTest(new BootstrapRequest(
                "BS_IT_ROLLBACK_M2", "应回滚商家二",
                "BS_IT_FreshAdm2", "新商户管理员", "ValidMerch!Pass#2026",
                "BS_IT_Dup_Root", "冲突超管", "ValidSys!Pass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_USERNAME);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class))
                .as("超管唯一约束冲突时，新插入的商家必须回滚").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class))
                .as("超管唯一约束冲突时，新插入的商户管理员也必须回滚").isEqualTo(1L);
    }

    @Test
    void rollsBackTransactionWhenDuplicateMerchantCodeViolatesUniqueConstraint() {
        var existingMerchant = new MerchantMapper.NewMerchant("BS_IT_DUP_CODE", "已有编码商家", "ACTIVE");
        merchantMapper.insert(existingMerchant);
        createdMerchantIds.add(existingMerchant.getId());

        assertThatThrownBy(() -> bootstrapService.createWithoutEmptyTableGuardForTest(new BootstrapRequest(
                "BS_IT_DUP_CODE", "冲突编码商家",
                "BS_IT_CodeAdm", "管理员", "ValidMerch!Pass#2026",
                "BS_IT_CodeRoot", "超管", "ValidSys!Pass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_MERCHANT_CODE);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
    }

    @Test
    void rollsBackAllEntitiesWhenSystemAdminInsertFailsUnexpectedly() {
        AtomicInteger calls = new AtomicInteger(0);
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) {
                throw new RuntimeException("模拟平台超级管理员写入故障");
            }
            return invocation.callRealMethod();
        }).when(sysUserMapper).insert(any());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_SYS_FAIL", "超管失败回滚店",
                "BS_IT_SysFailAdm", "商户管理员", "ValidMerch!Pass#2026",
                "BS_IT_SysFailRoot", "超级管理员", "ValidSys!Pass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.PERSISTENCE_FAILED);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class))
                .as("超管写入异常时商家必须整体回滚").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class))
                .as("超管写入异常时商户管理员也必须整体回滚").isZero();
    }

    @Test
    void rollsBackTransactionWhenMerchantInsertFailsUnexpectedly() {
        doThrow(new RuntimeException("模拟商家写入故障")).when(merchantMapper).insert(any());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_MERCH_FAIL", "商家失败回滚店",
                "BS_IT_MerchFailAdm", "商户管理员", "ValidMerch!Pass#2026",
                "BS_IT_MerchFailRoot", "超级管理员", "ValidSys!Pass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.PERSISTENCE_FAILED);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
    }

    @Test
    void rejectsConcurrentBootstrapWhenExternalConnectionHoldsNamedLock() throws Exception {
        String lockName = MySqlBootstrapLockManager.buildLockName("shop_pilot_auth_test");
        try (Connection externalConn = dataSource.getConnection()) {
            try (PreparedStatement ps = externalConn.prepareStatement("SELECT GET_LOCK(?, 0)")) {
                ps.setString(1, lockName);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).isEqualTo(1);
                }
            }

            try {
                assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                        "BS_IT_LOCKED", "并发锁测试店",
                        "BS_IT_LockedAdm", "商户管理员", "ValidMerch!Pass#2026",
                        "BS_IT_LockedRoot", "超级管理员", "ValidSys!Pass#2026")))
                        .isInstanceOf(BootstrapException.class)
                        .extracting(ex -> ((BootstrapException) ex).errorCode())
                        .isEqualTo(BootstrapErrorCode.CONCURRENT_BOOTSTRAP_IN_PROGRESS);

                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
            } finally {
                try (PreparedStatement ps = externalConn.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    ps.setString(1, lockName);
                    ps.executeQuery();
                }
            }
        }

        BootstrapResult result = bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_LOCKED", "并发锁测试店",
                "BS_IT_LockedAdm", "商户管理员", "ValidMerch!Pass#2026",
                "BS_IT_LockedRoot", "超级管理员", "ValidSys!Pass#2026"));
        track(result);
        assertThat(result.merchantId()).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(2L);
    }

    @Test
    void concurrentBootstrapThreadsAllowExactlyOneWinner() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Object> f1 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    return bootstrapService.bootstrap(new BootstrapRequest(
                            "BS_IT_RACE_1", "竞态商家一",
                            "BS_IT_RaceAdm1", "商户管理员一", "RaceOneMerch!Pass#2026",
                            "BS_IT_RaceRoot1", "超级管理员一", "RaceOneSys!Pass#2026"));
                } catch (BootstrapException ex) {
                    return ex;
                }
            });
            Future<Object> f2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    return bootstrapService.bootstrap(new BootstrapRequest(
                            "BS_IT_RACE_2", "竞态商家二",
                            "BS_IT_RaceAdm2", "商户管理员二", "RaceTwoMerch!Pass#2026",
                            "BS_IT_RaceRoot2", "超级管理员二", "RaceTwoSys!Pass#2026"));
                } catch (BootstrapException ex) {
                    return ex;
                }
            });

            Object r1 = f1.get(30, TimeUnit.SECONDS);
            Object r2 = f2.get(30, TimeUnit.SECONDS);

            List<BootstrapResult> successes = new ArrayList<>();
            List<BootstrapException> failures = new ArrayList<>();
            for (Object outcome : List.of(r1, r2)) {
                if (outcome instanceof BootstrapResult br) {
                    successes.add(br);
                    track(br);
                } else if (outcome instanceof BootstrapException be) {
                    failures.add(be);
                }
            }

            assertThat(successes).hasSize(1);
            assertThat(failures).hasSize(1);
            assertThat(failures.get(0).errorCode()).isIn(
                    BootstrapErrorCode.CONCURRENT_BOOTSTRAP_IN_PROGRESS,
                    BootstrapErrorCode.MERCHANT_ALREADY_EXISTS
            );
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(2L);
        } finally {
            pool.shutdownNow();
        }
    }
}
