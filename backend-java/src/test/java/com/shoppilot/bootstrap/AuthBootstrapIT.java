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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * 仅在已批准的专用测试 MySQL 库（shop_pilot_auth_test）执行的真实数据库集成测试。
 * 验证独立最小 Spring 上下文、MySQL 连接级命名锁、事务原子回滚、唯一约束与日志脱敏。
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
        // 清理可能由并发成功线程写入的行（仅限本类测试使用的 BS_IT_ 前缀）。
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
    void bootstrapsMerchantAndAdminAtomicallyWithBcrypt12AndNormalizedUsernameAndRedactedLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger("com.shoppilot.bootstrap");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        String rawPassword = "Bootstrap!RealMySql#2026";
        try {
            BootstrapResult result = bootstrapService.bootstrap(new BootstrapRequest(
                    "BS_IT_M01", "生产测试旗舰店", "BS_IT_Admin-01", "主管理员", rawPassword));
            createdUserIds.add(result.userId());
            createdMerchantIds.add(result.merchantId());

            assertThat(result.merchantId()).isPositive();
            assertThat(result.userId()).isPositive();
            assertThat(result.merchantCode()).isEqualTo("BS_IT_M01");
            assertThat(result.merchantStatus()).isEqualTo("ACTIVE");
            assertThat(result.username()).isEqualTo("bs_it_admin-01");
            assertThat(result.role()).isEqualTo("MERCHANT_ADMIN");
            assertThat(result.userStatus()).isEqualTo("ACTIVE");

            Merchant dbMerchant = merchantMapper.findById(result.merchantId());
            assertThat(dbMerchant).isNotNull();
            assertThat(dbMerchant.merchantCode()).isEqualTo("BS_IT_M01");
            assertThat(dbMerchant.name()).isEqualTo("生产测试旗舰店");
            assertThat(dbMerchant.status()).isEqualTo("ACTIVE");

            SysUser dbUser = sysUserMapper.findByUsername("bs_it_admin-01");
            assertThat(dbUser).isNotNull();
            assertThat(dbUser.id()).isEqualTo(result.userId());
            assertThat(dbUser.merchantId()).isEqualTo(result.merchantId());
            assertThat(dbUser.username()).isEqualTo("bs_it_admin-01");
            assertThat(dbUser.displayName()).isEqualTo("主管理员");
            assertThat(dbUser.role()).isEqualTo("MERCHANT_ADMIN");
            assertThat(dbUser.status()).isEqualTo("ACTIVE");
            assertThat(dbUser.merchantStatus()).isEqualTo("ACTIVE");
            assertThat(dbUser.passwordHash()).startsWith("$2a$12$");
            assertThat(passwordEncoder.matches(rawPassword, dbUser.passwordHash())).isTrue();
            assertThat(passwordEncoder.matches("WrongPassword!2026", dbUser.passwordHash())).isFalse();

            // 确认日志不含明文密码及 BCrypt 哈希。
            for (ILoggingEvent event : appender.list) {
                String msg = event.getFormattedMessage();
                assertThat(msg).doesNotContain(rawPassword);
                assertThat(msg).doesNotContain(dbUser.passwordHash());
                assertThat(msg).doesNotContain("$2a$");
            }
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void refusesSecondBootstrapAfterSuccessfulInitialization() {
        BootstrapResult first = bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_ONCE", "首次商家", "BS_IT_OnceAdmin", "首任管理员", "Once!StrongPass#2026"));
        createdUserIds.add(first.userId());
        createdMerchantIds.add(first.merchantId());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_SECOND", "二次商家", "BS_IT_SecondAdmin", "二次管理员", "Second!StrongPass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.MERCHANT_ALREADY_EXISTS);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(1L);
    }

    @Test
    void refusesWhenMerchantAlreadyExists() {
        var existing = new MerchantMapper.NewMerchant("BS_IT_EXIST_M", "已有商家", "ACTIVE");
        merchantMapper.insert(existing);
        createdMerchantIds.add(existing.getId());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_NEW_M", "新商家", "BS_IT_NewAdmin", "管理员", "Valid!StrongPass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.MERCHANT_ALREADY_EXISTS);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
    }

    @Test
    void refusesWhenUserAlreadyExistsEvenIfMerchantTableIsEmpty() {
        // SYSTEM_ADMIN 允许 merchant_id 为 NULL，可真实构造“merchant 为空但 sys_user 非空”的半初始化状态。
        var systemAdmin = new SysUserMapper.NewUser(
                null,
                "bs_it_sysadmin",
                passwordEncoder.encode("SysAdmin!Pass#2026"),
                "系统管理员",
                "SYSTEM_ADMIN",
                "ACTIVE"
        );
        sysUserMapper.insert(systemAdmin);
        createdUserIds.add(systemAdmin.getId());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_PARTIAL", "新商家", "BS_IT_NewAdmin2", "管理员", "Valid!StrongPass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.USER_ALREADY_EXISTS);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(1L);
    }

    @Test
    void rollsBackMerchantWhenDuplicateUsernameViolatesUniqueConstraint() {
        var existingUser = new SysUserMapper.NewUser(
                null,
                "bs_it_dup_user",
                passwordEncoder.encode("Existing!Pass#2026"),
                "既有系统管理员",
                "SYSTEM_ADMIN",
                "ACTIVE"
        );
        sysUserMapper.insert(existingUser);
        createdUserIds.add(existingUser.getId());

        // 大小写变体经规范化及 uk_user_username（ascii_general_ci）触发唯一约束冲突，已插入的商家必须完整回滚。
        assertThatThrownBy(() -> bootstrapService.createWithoutEmptyTableGuardForTest(new BootstrapRequest(
                "BS_IT_ROLLBACK_M", "应回滚商家", "BS_IT_Dup_User", "冲突管理员", "Valid!StrongPass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_USERNAME);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class))
                .as("用户唯一约束冲突时，新插入的商家必须已回滚").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(1L);
    }

    @Test
    void rollsBackTransactionWhenDuplicateMerchantCodeViolatesUniqueConstraint() {
        var existingMerchant = new MerchantMapper.NewMerchant("BS_IT_DUP_CODE", "已有编码商家", "ACTIVE");
        merchantMapper.insert(existingMerchant);
        createdMerchantIds.add(existingMerchant.getId());

        assertThatThrownBy(() -> bootstrapService.createWithoutEmptyTableGuardForTest(new BootstrapRequest(
                "BS_IT_DUP_CODE", "冲突编码商家", "BS_IT_CodeAdmin", "管理员", "Valid!StrongPass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.DUPLICATE_MERCHANT_CODE);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
    }

    @Test
    void rollsBackMerchantWhenUserInsertFailsUnexpectedly() {
        doThrow(new RuntimeException("模拟用户写入故障")).when(sysUserMapper).insert(any());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_USER_FAIL", "用户失败回滚店", "BS_IT_UserFail", "管理员", "Valid!StrongPass#2026")))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.PERSISTENCE_FAILED);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class))
                .as("用户写入异常时商家必须完整回滚").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
    }

    @Test
    void rollsBackTransactionWhenMerchantInsertFailsUnexpectedly() {
        doThrow(new RuntimeException("模拟商家写入故障")).when(merchantMapper).insert(any());

        assertThatThrownBy(() -> bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_MERCH_FAIL", "商家失败回滚店", "BS_IT_MerchFail", "管理员", "Valid!StrongPass#2026")))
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
                        "BS_IT_LOCKED", "并发锁测试店", "BS_IT_LockedAdm", "管理员", "Valid!StrongPass#2026")))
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

        // 外部连接释放锁后，初始化恢复可用。
        BootstrapResult result = bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_LOCKED", "并发锁测试店", "BS_IT_LockedAdm", "管理员", "Valid!StrongPass#2026"));
        createdUserIds.add(result.userId());
        createdMerchantIds.add(result.merchantId());
        assertThat(result.merchantId()).isPositive();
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
                            "BS_IT_RACE_1", "竞态商家一", "BS_IT_RaceAdm1", "管理员一", "RaceOne!Pass#2026"));
                } catch (BootstrapException ex) {
                    return ex;
                }
            });
            Future<Object> f2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    return bootstrapService.bootstrap(new BootstrapRequest(
                            "BS_IT_RACE_2", "竞态商家二", "BS_IT_RaceAdm2", "管理员二", "RaceTwo!Pass#2026"));
                } catch (BootstrapException ex) {
                    return ex;
                }
            });

            Object r1 = f1.get(20, TimeUnit.SECONDS);
            Object r2 = f2.get(20, TimeUnit.SECONDS);

            List<BootstrapResult> successes = new ArrayList<>();
            List<BootstrapException> failures = new ArrayList<>();
            for (Object outcome : List.of(r1, r2)) {
                if (outcome instanceof BootstrapResult br) {
                    successes.add(br);
                    createdUserIds.add(br.userId());
                    createdMerchantIds.add(br.merchantId());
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
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }
}
