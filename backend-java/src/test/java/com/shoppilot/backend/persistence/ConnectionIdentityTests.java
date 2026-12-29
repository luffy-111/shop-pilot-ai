package com.shoppilot.backend.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.lettuce.core.protocol.AsyncCommand;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.ConnectionInitializer;
import io.lettuce.core.protocol.RedisHandshakeHandler;
import io.lettuce.core.resource.ClientResources;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shoppilot.backend.persistence.IntegrationEndpoint.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConnectionIdentityTests {
    private static final String UUID_OK = UUID.randomUUID().toString();
    private static final String RUN = "a".repeat(40);
    private static final String CLIENT = "id=42 db=15 user=" + RC_REDIS_USER;
    private final Map<String, String> config = Map.of(
            "AUTH_TEST_ENV", "OSAKA_SSH_TEST", "AUTH_TEST_SCOPE", "RC_DB",
            "AUTH_TEST_DB_HOST", LOOPBACK, "AUTH_TEST_DB_PORT", "55823",
            "AUTH_TEST_DB_NAME", RC, "AUTH_TEST_DB_USERNAME", RC_USER,
            "AUTH_TEST_DB_PASSWORD", UUID.randomUUID().toString(), "AUTH_TEST_DB_SERVER_UUID", UUID_OK);
    private final IntegrationEndpoint endpoint = new IntegrationEndpoint(Scope.RC_DB, config);

    @Test void rcIdentityAcceptsApprovedContract() throws SQLException {
        assertThat(endpoint.schema).isEqualTo("shop_pilot_rc_test");
        assertThat(endpoint.user).isEqualTo("shop_pilot_rc_test_user").hasSizeLessThanOrEqualTo(32);
        var source = mock(DataSource.class);
        var connection = physical(0);
        when(source.getConnection()).thenReturn(connection);
        try (var accepted = endpoint.guarded(source).getConnection()) {
            assertThat(accepted).isSameAs(connection);
            verify(connection).createStatement();
        }
        verify(connection).close();
    }

    @ParameterizedTest
    @CsvSource({
            "AUTH_TEST_DB_NAME,shop_pilot_rc_integration_test",
            "AUTH_TEST_DB_USERNAME,shop_pilot_rc_integration_test_user",
            "AUTH_TEST_DB_USERNAME,123456789012345678901234567890123",
            "AUTH_TEST_DB_NAME,SHOP_PILOT_RC_TEST",
            "AUTH_TEST_DB_USERNAME,SHOP_PILOT_RC_TEST_USER",
            "AUTH_TEST_DB_NAME,shop_pilot_rc_test_extra",
            "AUTH_TEST_DB_USERNAME,shop_pilot_rc_test_user_extra"
    })
    void rcIdentityRejectsUnapprovedConfiguration(String key, String value) {
        var changed = new java.util.HashMap<>(config);
        changed.put(key, value);
        assertThatIllegalStateException().isThrownBy(() -> new IntegrationEndpoint(Scope.RC_DB, changed))
                .withMessageContaining(value.length() > 32 ? "MySQL 用户名长度" : key);
    }

    private Connection physical(int wrongColumn) throws SQLException {
        Connection c = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet row = mock(ResultSet.class);
        when(c.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery("SELECT DATABASE(),CURRENT_USER(),@@server_uuid,@@session.time_zone,VERSION()"))
                .thenReturn(row);
        when(row.next()).thenReturn(true);
        String[] fields = {RC, RC_USER + "@127.0.0.1", UUID_OK, "+00:00", "8.0.46"};
        for (int i = 1; i <= fields.length; i++) {
            when(row.getString(i)).thenReturn(i == wrongColumn ? "mismatch" : fields[i - 1]);
        }
        when(c.isValid(anyInt())).thenReturn(true);
        when(c.getAutoCommit()).thenReturn(true);
        when(c.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_REPEATABLE_READ);
        return c;
    }

    private GenericApplicationContext context(String type) {
        var ctx = new GenericApplicationContext();
        if (type != null) {
            ctx.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("fixture", Map.of("spring.datasource.type", type)));
        }
        return ctx;
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "com.zaxxer.hikari.HikariDataSource")
    void p1InstallsBeforeFirstUse(String type) throws Exception {
        var driver = mock(DataSource.class);
        var probe = physical(0);
        when(driver.getConnection()).thenReturn(probe);
        try (var ctx = context(type)) {
            endpoint.installPoolGuard(ctx, driver);
            ctx.registerBean("dataSource", HikariDataSource.class, () -> new HikariDataSource());
            ctx.refresh();
            var pool = ctx.getBean(HikariDataSource.class);
            assertThat(pool.getDataSource()).isNotNull().isNotSameAs(driver);
            assertThat(pool.isRunning()).isFalse();
            verify(probe).createStatement();
            verify(probe).close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.springframework.jdbc.datasource.DriverManagerDataSource",
            "org.apache.tomcat.jdbc.pool.DataSource", "unknown", ""})
    void p1RejectsTypeBeforeConnecting(String type) {
        var driver = mock(DataSource.class);
        try (var ctx = context(type)) {
            assertThatIllegalStateException().isThrownBy(() -> endpoint.installPoolGuard(ctx, driver))
                    .withMessageContaining("spring.datasource.type");
            verifyNoInteractions(driver);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "manual", "foreign", "extra", "preset", "ignored", "replaced"})
    void p1RequiresExactlyOneIntactGuard(String scenario) {
        var driver = mock(DataSource.class);
        var other = mock(DataSource.class);
        try (var ctx = context(null); var pool = new HikariDataSource()) {
            endpoint.installPoolGuard(ctx, driver);
            String expected = "Hikari 守卫完整性";
            switch (scenario) {
                case "missing" -> { }
                case "manual" -> ctx.getBeanFactory().registerSingleton("dataSource", pool);
                case "foreign", "extra" -> {
                    if ("extra".equals(scenario)) ctx.registerBean("dataSource", HikariDataSource.class, () -> pool);
                    ctx.registerBean("foreign", DriverManagerDataSource.class,
                            () -> new DriverManagerDataSource("jdbc:disabled:synthetic"));
                    expected = "仅允许唯一 Hikari 数据源";
                }
                case "preset" -> {
                    pool.setDataSource(other);
                    ctx.registerBean("dataSource", HikariDataSource.class, () -> pool);
                    expected = "Hikari 初始化顺序";
                }
                case "ignored" -> {
                    ctx.registerBean("dataSource", HikariDataSource.class, () -> mock(HikariDataSource.class));
                    expected = "Hikari 守卫安装失败";
                }
                case "replaced" -> {
                    ctx.registerBean("dataSource", HikariDataSource.class, () -> pool);
                    ctx.getBeanFactory().addBeanPostProcessor(new BeanPostProcessor() {
                        @Override public Object postProcessAfterInitialization(Object bean, String name) {
                            if (bean == pool) pool.setDataSource(other);
                            return bean;
                        }
                    });
                }
                default -> throw new AssertionError(scenario);
            }
            assertThatThrownBy(ctx::refresh).hasStackTraceContaining(expected);
            verifyNoInteractions(driver, other);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5})
    void rejectsUntrustedPhysicalConnectionBeforeUpdate(int column) throws Exception {
        var source = mock(DataSource.class);
        var c = physical(column);
        when(source.getConnection()).thenReturn(c);
        var guarded = endpoint.guarded(source);
        assertThatIllegalStateException().isThrownBy(() -> guarded.getConnection().prepareStatement("UPDATE probe SET n=1"));
        verify(c).close();
        verify(c, never()).prepareStatement(anyString());
    }

    @Test void hikariRechecksReplacementAfterEviction() throws Exception {
        var driver = mock(DataSource.class);
        var first = physical(0);
        var replacement = physical(3);
        String password = UUID.randomUUID().toString();
        when(driver.getConnection(RC_USER, password)).thenReturn(first, replacement);
        try (var pool = new HikariDataSource()) {
            pool.setMinimumIdle(0);
            pool.setMaximumPoolSize(1);
            pool.setInitializationFailTimeout(-1);
            pool.setConnectionTimeout(1500);
            pool.setUsername(RC_USER);
            pool.setPassword(password);
            endpoint.poolGuard(driver).postProcessBeforeInitialization(pool, "dataSource");
            try (var c = pool.getConnection()) {
                assertThat(c.unwrap(Connection.class)).isSameAs(first);
                pool.getHikariPoolMXBean().softEvictConnections();
            }
            assertThatThrownBy(() -> pool.getConnection().prepareStatement("UPDATE probe SET n=1"))
                    .isInstanceOf(SQLException.class);
            verify(first).createStatement();
            verify(replacement).createStatement();
            verify(replacement).close();
            verify(replacement, never()).prepareStatement(anyString());
            verify(driver, times(2)).getConnection(RC_USER, password);
        }
    }

    private final ConnectionInitializer guard = IdentityRedisClient.guard(
            channel -> CompletableFuture.completedFuture(null), RUN, RC_REDIS_USER);
    private final AtomicInteger writes = new AtomicInteger();

    private void handshake(String run, String client, boolean allowed) {
        var resources = mock(ClientResources.class, RETURNS_DEEP_STUBS);
        var handler = new RedisHandshakeHandler(guard, resources, Duration.ofSeconds(5));
        var channel = new EmbeddedChannel(handler, new ChannelInboundHandlerAdapter() {
            @Override public void channelActive(ChannelHandlerContext ctx) {
                writes.incrementAndGet();
                ctx.writeAndFlush("SET synthetic 1");
            }
        });
        try {
            int before = writes.get();
            assertThat(handler.channelInitialized().toCompletableFuture()).isNotDone();
            reply(channel, CommandType.INFO, "# Server\r\nrun_id:" + run + "\r\n");
            if (run.equals(RUN)) {
                assertThat(writes.get()).isEqualTo(before);
                reply(channel, CommandType.CLIENT, client);
            }
            channel.runPendingTasks();
            assertThat(channel.isOpen()).isEqualTo(allowed);
            assertThat(handler.channelInitialized().toCompletableFuture().isCompletedExceptionally()).isEqualTo(!allowed);
            assertThat(writes.get()).isEqualTo(before + (allowed ? 1 : 0));
            assertThat((Object) channel.readOutbound()).isEqualTo(allowed ? "SET synthetic 1" : null);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private void reply(EmbeddedChannel channel, CommandType type, String value) {
        AsyncCommand<?, ?, ?> command = channel.readOutbound();
        assertThat(command.getType()).isEqualTo(type);
        command.getOutput().set(ByteBuffer.wrap(value.getBytes(StandardCharsets.UTF_8)));
        command.complete();
    }

    @Test void firstAndRebuiltChannelsValidateBeforeWrite() {
        handshake(RUN, CLIENT, true);
        handshake(RUN, CLIENT, true);
    }

    @Test void wrongRunIdClosesChannel() {
        handshake("b".repeat(40), CLIENT, false);
    }

    @Test void reconnectRejectsChangedAclUserBeforeWrite() {
        handshake(RUN, CLIENT, true);
        handshake(RUN, "db=15 user=" + RC_USER, false);
        assertThat(writes.get()).isOne();
    }

    @Test void reconnectCannotReuseEarlierAuthentication() {
        handshake(RUN, CLIENT, true);
        handshake("b".repeat(40), CLIENT, false);
        assertThat(writes.get()).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"db=0 user=" + RC_REDIS_USER, "db=15 user=default", "db=150 user=" + RC_REDIS_USER,
            "db=15 user=" + RC_USER, "db=15 user=" + AUTH_REDIS_USER})
    void rejectsWrongClientIdentity(String info) {
        handshake(RUN, info, false);
    }
}
