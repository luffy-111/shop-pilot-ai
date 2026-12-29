package com.shoppilot.backend.persistence;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import javax.sql.DataSource;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Arrays;

/** 只读进程环境。测试类决定用途，调用者不能通过指定库名改变用途。 */
public final class IntegrationEndpoint {
    public static final String RC = "shop_pilot_rc_test";
    static final String AUTH = "shop_pilot_auth_test";
    static final String RC_USER = RC + "_user";
    static final String RC_SCHEMA_AUDIT = "shop_pilot_rc_schema_audit";
    public static final String AUTH_USER = AUTH + "_user";
    static final String LOOPBACK = "127.0.0.1";
    static final int REDIS_PORT = 55824;
    static final String RC_REDIS_USER = "shop_pilot_rc_redis";
    static final String AUTH_REDIS_USER = "shop_pilot_auth_redis";
    enum Scope { BOOTSTRAP, REDIS_ONLY, RC_DB, RC, REDIS_FAULT }
    private final Scope scope;
    private final Map<String,String> env;
    final String schema;
    final String user;

    IntegrationEndpoint(Scope scope, Map<String,String> source) {
        this.scope = scope;
        env = Map.copyOf(source.entrySet().stream().filter(e -> e.getKey().startsWith("AUTH_TEST_"))
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
        expect("AUTH_TEST_ENV", "OSAKA_SSH_TEST");
        expect("AUTH_TEST_SCOPE", scope.name());
        boolean auth = scope == Scope.BOOTSTRAP;
        schema = auth ? AUTH : RC;
        user = auth ? AUTH_USER : RC_USER;
        if (scope != Scope.REDIS_ONLY) {
            expect("AUTH_TEST_DB_HOST", LOOPBACK);
            expect("AUTH_TEST_DB_PORT", "55823");
            check(!java.util.Set.of("shop_pilot", "shop_pilot_v1_release", "shop_pilot_lite02_test")
                    .contains(required("AUTH_TEST_DB_NAME")), "禁止的数据库");
            expect("AUTH_TEST_DB_NAME", schema);
            check(required("AUTH_TEST_DB_USERNAME").length() <= 32, "MySQL 用户名长度");
            expect("AUTH_TEST_DB_USERNAME", user);
            required("AUTH_TEST_DB_PASSWORD");
            check(required("AUTH_TEST_DB_SERVER_UUID").matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}"), "DB UUID");
        }
        if (redisNeeded()) {
            expect("AUTH_TEST_REDIS_HOST", LOOPBACK);
            expect("AUTH_TEST_REDIS_PORT", Integer.toString(REDIS_PORT));
            expect("AUTH_TEST_REDIS_DATABASE", "15");
            expect("AUTH_TEST_REDIS_USERNAME", approvedRedisUser());
            required("AUTH_TEST_REDIS_PASSWORD");
            check(required("AUTH_TEST_REDIS_RUN_ID").matches("[a-f0-9]{40}"), "Redis run_id");
        }
    }

    private String approvedRedisUser() {
        return switch (scope) {
            case RC -> RC_REDIS_USER;
            case REDIS_ONLY -> AUTH_REDIS_USER;
            default -> throw new IllegalStateException("当前用途不允许普通 Redis 连接");
        };
    }

    private boolean redisNeeded() {
        return scope == Scope.RC || scope == Scope.REDIS_ONLY;
    }

    static void check(boolean ok, String field) {
        if (!ok) throw new IllegalStateException("测试目标未授权或缺少配置 " + field);
    }

    private String required(String key) {
        String value = env.get(key);
        check(value != null && !value.isBlank(), key);
        return value;
    }

    private void expect(String key, String value) {
        check(required(key).equals(value), key);
    }

    static String url(String schema) {
        return "jdbc:mysql://" + LOOPBACK + ":55823/" + schema
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000"
                + "&sslMode=REQUIRED&autoReconnect=false";
    }

    void verifyIdentity(String db, String account, String uuid) {
        verifyIdentity(db, account, uuid, user);
    }

    private void verifyIdentity(String db, String account, String uuid, String expectedUser) {
        check(schema.equals(db) && (expectedUser + "@127.0.0.1").equals(account), "DATABASE/CURRENT_USER");
        expect("AUTH_TEST_DB_SERVER_UUID", uuid);
    }

    Connection open() throws SQLException {
        check(scope != Scope.REDIS_ONLY, "MySQL");
        return verified(DriverManager.getConnection(url(schema), user, required("AUTH_TEST_DB_PASSWORD")));
    }

    // 审计仅用一次物理连接。凭据不进入 Spring 属性，连接不注册为 Bean。
    void auditSchema(V004SchemaContract contract) {
        check(scope == Scope.RC || scope == Scope.RC_DB, "RC Schema Audit");
        expect("AUTH_TEST_SCHEMA_AUDIT_USERNAME", RC_SCHEMA_AUDIT);
        String password = required("AUTH_TEST_SCHEMA_AUDIT_PASSWORD");
        check(!password.equals(required("AUTH_TEST_DB_PASSWORD")), "审计和运行密码必须独立");
        var source = new DriverManagerDataSource(url(schema), RC_SCHEMA_AUDIT, password);
        try (var connection = verified(source.getConnection(), RC_SCHEMA_AUDIT)) {
            connection.setReadOnly(true);
            contract.verifyRcTables(new JdbcTemplate(new SingleConnectionDataSource(connection, true)));
        } catch (SQLException e) {
            throw new IllegalStateException("RC 结构审计连接失败 " + e.getSQLState());
        }
    }

    private Connection verified(Connection c) throws SQLException {
        return verified(c, user);
    }

    private Connection verified(Connection c, String expectedUser) throws SQLException {
        try (var stmt = c.createStatement();
             var row = stmt.executeQuery("SELECT DATABASE(),CURRENT_USER(),@@server_uuid,@@session.time_zone,VERSION()")) {
            check(row.next() && "+00:00".equals(row.getString(4)) && row.getString(5).startsWith("8.0."), "MySQL UTC");
            verifyIdentity(row.getString(1), row.getString(2), row.getString(3), expectedUser);
            return c;
        } catch (SQLException | RuntimeException e) {
            c.close();
            throw e;
        }
    }

    // Hikari 在建池、扩容和替换失效连接时均通过该入口获取物理连接。
    DataSource guarded(DataSource source) {
        return new AbstractDataSource() {
            private volatile boolean rejected;

            private Connection accept(Connection connection) throws SQLException {
                try {
                    return verified(connection);
                } catch (SQLException | RuntimeException failure) {
                    rejected = true;
                    throw failure;
                }
            }

            @Override public Connection getConnection() throws SQLException {
                check(!rejected, "MySQL 连接已隔离");
                return accept(source.getConnection());
            }

            @Override public Connection getConnection(String username, String password) throws SQLException {
                check(!rejected && user.equals(username), "MySQL user");
                return accept(source.getConnection(username, password));
            }
        };
    }

    static final class PoolGuard implements BeanPostProcessor {
        private final DataSource guarded;
        private HikariDataSource installed;

        private PoolGuard(DataSource guarded) {
            this.guarded = guarded;
        }

        @Override public Object postProcessBeforeInitialization(Object bean, String name) {
            if (!(bean instanceof DataSource)) return bean;
            check(bean.getClass() == HikariDataSource.class && installed == null, "仅允许唯一 Hikari 数据源");
            var pool = (HikariDataSource) bean;
            check(!pool.isRunning() && !pool.isClosed() && pool.getDataSource() == null, "Hikari 初始化顺序");
            pool.setDataSource(guarded);
            check(pool.getDataSource() == guarded, "Hikari 守卫安装失败");
            installed = pool;
            return bean;
        }

        void verifyStartup(GenericApplicationContext ctx) {
            // 在所有单例完成初始化后核对最终暴露的对象，防止漏装、额外路径或后续替换。
            var names = ctx.getBeanNamesForType(DataSource.class);
            check(names.length == 1 && installed != null && ctx.getBeanFactory().containsSingleton(names[0])
                    && ctx.getBean(names[0]) == installed && !installed.isClosed()
                    && installed.getDataSource() == guarded, "Hikari 守卫完整性");
            try (var ignored = guarded.getConnection()) {
                // 复用物理连接身份核验。只有配置和守卫均已确认才允许主动预检。
            } catch (SQLException e) {
                throw new IllegalStateException("测试 MySQL 预检失败 " + e.getSQLState());
            }
        }
    }

    PoolGuard poolGuard(DataSource source) {
        return new PoolGuard(guarded(source));
    }

    void installPoolGuard(GenericApplicationContext ctx, DataSource source) {
        var spring = ctx.getEnvironment();
        String key = "spring.datasource.type";
        check(!spring.containsProperty(key) || HikariDataSource.class.getName().equals(spring.getProperty(key)), key);
        check(ctx.getParent() == null, "禁止继承其他数据源");
        var guard = poolGuard(source);
        ctx.getBeanFactory().addBeanPostProcessor(guard);
        ctx.registerBean("mysqlGuardVerification", SmartInitializingSingleton.class,
                () -> () -> guard.verifyStartup(ctx), definition -> definition.setLazyInit(false));
    }

    LettuceConnectionFactory redisFactory() {
        check(redisNeeded(), "Redis");
        var target = new RedisStandaloneConfiguration(LOOPBACK, REDIS_PORT);
        target.setDatabase(15);
        target.setUsername(approvedRedisUser());
        target.setPassword(required("AUTH_TEST_REDIS_PASSWORD"));
        var client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofSeconds(5)).shutdownTimeout(Duration.ZERO).build();
        return IdentityRedisClient.factory(target, client, required("AUTH_TEST_REDIS_RUN_ID"));
    }

    void verifyRedis(org.springframework.data.redis.connection.RedisConnection connection) {
        var info = connection.serverCommands().info("server");
        check(info != null, "Redis INFO");
        expect("AUTH_TEST_REDIS_RUN_ID", info.getProperty("run_id"));
        Object client = connection.execute("CLIENT", "INFO".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var tokens = Arrays.asList((client instanceof String s ? s : "").trim().split(" +"));
        check(tokens.contains("db=15") && tokens.contains("user=" + approvedRedisUser()),
                "Redis CLIENT INFO");
    }

    private void install(ConfigurableApplicationContext ctx) {
        var spring = ctx.getEnvironment();
        for (String key : new String[]{"spring.data.redis.url", "spring.data.redis.cluster.nodes",
                "spring.data.redis.sentinel.master", "spring.datasource.jndi-name",
                "spring.datasource.hikari.jdbc-url", "spring.datasource.hikari.data-source-class-name"}) {
            check(!spring.containsProperty(key), key);
        }
        Map<String,Object> values = new HashMap<>();
        values.put("spring.sql.init.mode", "never");
        values.put("spring.datasource.hikari.jdbc-url", url(schema));
        values.put("spring.datasource.hikari.username", user);
        values.put("spring.datasource.hikari.password", required("AUTH_TEST_DB_PASSWORD"));
        installPoolGuard((GenericApplicationContext) ctx,
                new DriverManagerDataSource(url(schema), user, required("AUTH_TEST_DB_PASSWORD")));
        values.put("spring.datasource.url", url(schema));
        values.put("spring.datasource.username", user);
        values.put("spring.datasource.password", required("AUTH_TEST_DB_PASSWORD"));
        if (redisNeeded()) {
            var factory = redisFactory();
            try {
                factory.afterPropertiesSet();
                factory.start();
                try (var conn = factory.getConnection()) { verifyRedis(conn); }
            } finally { factory.destroy(); }
            values.put("spring.data.redis.host", LOOPBACK);
            values.put("spring.data.redis.port", REDIS_PORT);
            values.put("spring.data.redis.database", 15);
            values.put("spring.data.redis.username", required("AUTH_TEST_REDIS_USERNAME"));
            values.put("spring.data.redis.password", required("AUTH_TEST_REDIS_PASSWORD"));
        }
        if (redisNeeded()) {
            // 注册在自动配置之前，保留 LettuceConnectionFactory 的共享连接和生命周期。
            ((GenericApplicationContext) ctx).registerBean("redisConnectionFactory",
                    LettuceConnectionFactory.class, this::redisFactory);
        }
        spring.getPropertySources().addFirst(new MapPropertySource("verifiedTestTarget", values));
        System.out.printf("测试目标配置已加载 source=process scope=%s schema=%s redis15=%s%n", scope, schema, redisNeeded());
    }

    @Order(-100)
    public abstract static class Setup implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        abstract Scope scope();
        public void initialize(ConfigurableApplicationContext ctx) {
            new IntegrationEndpoint(scope(), System.getenv()).install(ctx);
        }
    }
    public static final class Bootstrap extends Setup { Scope scope() { return Scope.BOOTSTRAP; } }
    public static final class Database extends Setup { Scope scope() { return Scope.RC_DB; } }
    public static final class Business extends Setup { Scope scope() { return Scope.RC; } }
    @Order(-200)
    public static final class MySqlFault implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        public void initialize(ConfigurableApplicationContext ctx) {
            new IntegrationEndpoint(Scope.RC, System.getenv()).mysqlFault(Boolean.getBoolean("auth.test.mysql.fault"));
        }
    }

    public static final class RedisFault extends Setup {
        Scope scope() {
            redisFault(System.getenv(), Boolean.getBoolean("phase07.redis.fault"));
            return Scope.REDIS_FAULT;
        }
    }

    static void redisFault(Map<String,String> env, boolean enabled) {
        check(enabled && "DISPOSABLE".equals(env.get("PHASE07_REDIS_PURPOSE")), "Redis fault");
        String id = env.getOrDefault("PHASE07_REDIS_RUN_ID", "");
        String normal = env.getOrDefault("AUTH_TEST_REDIS_RUN_ID", "");
        check("REDIS_FAULT".equals(env.get("AUTH_TEST_SCOPE")) && LOOPBACK.equals(env.get("PHASE07_REDIS_HOST")) && "55825".equals(env.get("PHASE07_REDIS_PORT"))
                && id.matches("[a-f0-9]{40}") && normal.matches("[a-f0-9]{40}") && !id.equals(normal)
                && !env.getOrDefault("PHASE07_REDIS_ADMIN_USER","").isBlank()
                && !env.getOrDefault("PHASE07_REDIS_ADMIN_PASSWORD","").isBlank(), "隔离 Redis");
    }

    void mysqlFault(boolean enabled) {
        check(enabled && scope == Scope.RC, "MySQL fault");
        expect("AUTH_TEST_MYSQL_FAULT_DATABASE", RC);
        expect("AUTH_TEST_MYSQL_FAULT_SERVER_UUID", required("AUTH_TEST_DB_SERVER_UUID"));
    }
}
