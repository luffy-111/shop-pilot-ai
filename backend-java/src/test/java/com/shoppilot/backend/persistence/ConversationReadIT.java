package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ConversationService;
import com.shoppilot.backend.dto.ConversationListQuery;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.mybatis.spring.SqlSessionTemplate;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("auth-integration")
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(ConversationReadIT.ProbeConfig.class)
class ConversationReadIT {
    @org.junit.jupiter.api.extension.RegisterExtension
    final FixtureCleanup resources = new FixtureCleanup();
    private static final String PATH = "/api/v1/conversations";
    private static final String PREFIX = "shop-pilot:test:conversation-read:" + UUID.randomUUID() + ":";
    private static final Set<String> TABLES = Set.of("merchant", "sys_user", "product", "orders", "order_item",
            "refund", "conversation", "agent_execution", "chat_message", "knowledge_document");
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 11, 9, 5, 38, 6, 692_000_000);
    private static Map<String, Long> baselineRows;
    private static Long baselineKeys;
    private static String passwordHash;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired ReadProbe probe;
    @Autowired SqlSessionTemplate sqlSessions;
    @Autowired ConversationService service;
    @MockitoSpyBean ConversationMapper mapper;
    @MockitoSpyBean StringRedisTemplate redis;
    @MockitoSpyBean PlatformTransactionManager transactions;
    private record Owner(Long merchant, Long user) { }
    private record TestUser(Long merchant, String username) { }
    private final Map<Long, String> merchants = new LinkedHashMap<>();
    private final Map<Long, TestUser> users = new LinkedHashMap<>();
    private final Map<Long, Owner> conversations = new ConcurrentHashMap<>();
    private final Set<String> tokenKeys = new HashSet<>();
    private Long merchantA;
    private Long merchantB;
    private Long userA;
    private Long userA2;
    private Long userB;
    private String tokenA;
    private String tokenA2;
    private String tokenB;
    private String adminToken;

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeConfig {
        @Bean ReadProbe conversationReadProbe() { return new ReadProbe(); }
    }

    /** 仅观察会话查询；慢 SQL 只在测试 JDBC 边界注入。 */
    @Intercepts({
            @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
            @Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class})
    })
    public static class ReadProbe implements Interceptor {
        record Observation(String method, int connectionId, int isolation, boolean readOnly, boolean autoCommit) { }
        final List<Observation> operations = new ArrayList<>();
        final List<Integer> timeouts = new ArrayList<>();
        final Map<String, Integer> delays = new HashMap<>();
        final Set<String> applied = new HashSet<>();
        Runnable afterCount;
        boolean jdbcTimeoutSeen;

        void reset() { operations.clear(); timeouts.clear(); delays.clear(); applied.clear(); afterCount = null; jdbcTimeoutSeen = false; }

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            if (invocation.getTarget() instanceof Executor executor) {
                var mapped = (MappedStatement) invocation.getArgs()[0];
                if (!mapped.getId().startsWith(ConversationMapper.class.getName() + ".")) return invocation.proceed();
                String method = mapped.getId().substring(mapped.getId().lastIndexOf('.') + 1);
                var connection = executor.getTransaction().getConnection();
                operations.add(new Observation(method, System.identityHashCode(connection), connection.getTransactionIsolation(),
                        connection.isReadOnly(), connection.getAutoCommit()));
                try {
                    Object result = invocation.proceed();
                    if (method.equals("countByOwner") && afterCount != null) {
                        Runnable callback = afterCount;
                        afterCount = null;
                        callback.run();
                    }
                    return result;
                } catch (Throwable failure) {
                    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                        if (cause instanceof SQLTimeoutException) jdbcTimeoutSeen = true;
                    }
                    throw failure;
                }
            }
            var handler = (StatementHandler) invocation.getTarget();
            var mapped = (MappedStatement) SystemMetaObject.forObject(handler).getValue("delegate.mappedStatement");
            if (!mapped.getId().startsWith(ConversationMapper.class.getName() + ".")) return invocation.proceed();
            String method = mapped.getId().substring(mapped.getId().lastIndexOf('.') + 1);
            Integer delay = delays.remove(method);
            if (delay != null) {
                var bound = handler.getBoundSql();
                String owner = "WHERE merchant_id = ? AND user_id = ?";
                assertThat(bound.getSql()).contains(owner);
                SystemMetaObject.forObject(bound).setValue("sql", bound.getSql().replace(owner, owner + " AND SLEEP(" + delay + ") = 0"));
                applied.add(method);
            }
            var statement = (Statement) invocation.proceed();
            timeouts.add(statement.getQueryTimeout());
            return statement;
        }
    }

    @DynamicPropertySource
    static void dedicatedEnvironment(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000");
        registry.add("spring.datasource.username", () -> "shop_pilot_auth_test");
        registry.add("spring.data.redis.host", () -> "192.168.82.100");
        registry.add("spring.data.redis.port", () -> 6379);
        registry.add("spring.data.redis.database", () -> 15);
        registry.add("auth.redis-key-prefix", () -> PREFIX);
    }

    @BeforeAll
    static void verifyEnvironment(@Autowired HikariDataSource source, @Autowired JdbcTemplate jdbc,
                                  @Autowired StringRedisTemplate redis, @Autowired PasswordEncoder encoder) {
        assertThat(source.getJdbcUrl()).startsWith("jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test?");
        assertThat(source.getUsername()).isEqualTo("shop_pilot_auth_test");
        var factory = (LettuceConnectionFactory) redis.getConnectionFactory();
        assertThat(factory.getHostName()).isEqualTo("192.168.82.100");
        assertThat(factory.getPort()).isEqualTo(6379);
        assertThat(factory.getDatabase()).isEqualTo(15);
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
        assertThat(jdbc.queryForList(LegacySchema.BASE_TABLES, String.class)).containsExactlyInAnyOrderElementsOf(TABLES);
        baselineRows = rowCounts(jdbc);
        baselineKeys = keyCount(redis);
        passwordHash = encoder.encode("conversation-read-integration-only");
        System.out.println("V13 专用环境确认：shop_pilot_auth_test、UTC、Redis DB 15；十表基线=" + baselineRows + "，Redis 键数=" + baselineKeys);
    }

    @BeforeEach
    void fixtures() throws Exception {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        String name = "cl" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        merchantA = merchant(name + "a"); merchantB = merchant(name + "b");
        userA = user(merchantA, name + "a", "MERCHANT_ADMIN");
        userA2 = user(merchantA, name + "c", "MERCHANT_ADMIN");
        userB = user(merchantB, name + "b", "MERCHANT_ADMIN");
        user(null, name + "s", "SYSTEM_ADMIN");
        tokenA = login(name + "a"); tokenA2 = login(name + "c"); tokenB = login(name + "b"); adminToken = login(name + "s");
        var real = sqlSessions.getMapper(ConversationMapper.class);
        doAnswer(call -> real.countByOwner(call.getArgument(0), call.getArgument(1))).when(mapper).countByOwner(any(), any());
        doAnswer(call -> real.findPageByOwner(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3)))
                .when(mapper).findPageByOwner(any(), any(), anyInt(), anyLong());
        probe.reset();
    }

    @AfterEach
    void cleanup() {
        if (!resources.canClean("merchants="+merchants.keySet()+", users="+users.keySet())) return;
        probe.reset();
        if (merchants.isEmpty()) return;
        boolean databaseReady=resources.attempt("确认专用数据库", () -> assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test"));
        resources.attempt("清理本轮登录键", () -> { if (!tokenKeys.isEmpty()) redis.delete(tokenKeys); });
        resources.attempt("检查本轮登录键残留", () -> assertNoOwnedKeys(redis));
        if (databaseReady) {
            conversations.forEach((id, owner) -> resources.attempt("清理本轮 conversations id="+id, () -> jdbc.update("DELETE FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?", id, owner.merchant(), owner.user())));
            users.forEach((id, owner) -> resources.attempt("清理本轮 users id="+id, () -> jdbc.update("DELETE FROM sys_user WHERE id = ? AND username = ? AND merchant_id <=> ?", id, owner.username(), owner.merchant())));
            merchants.forEach((id, code) -> resources.attempt("清理本轮商家 id="+id, () -> jdbc.update("DELETE FROM merchant WHERE id = ? AND merchant_code = ?", id, code)));
            resources.attempt("检查数据库残留", () -> assertThat(rowCounts(jdbc)).isEqualTo(baselineRows));
        }
        resources.attempt("检查 Redis 键数", () -> assertThat(keyCount(redis)).isEqualTo(baselineKeys));
    }

    @AfterAll
    static void verifyCleanup(@Autowired JdbcTemplate jdbc, @Autowired StringRedisTemplate redis) {
        if (baselineRows == null) return;
        var after = rowCounts(jdbc);
        var keys = keyCount(redis);
        assertThat(after).isEqualTo(baselineRows);
        assertThat(keys).isEqualTo(baselineKeys);
        assertNoOwnedKeys(redis);
        System.out.println("V13 清理确认：十表结束=" + after + "，Redis 键数=" + keys + "，本轮命名空间无残留。");
    }

    @Test
    void defaultsCustomPagesAndBeyondLastPageKeepStableNumericIdOrder() throws Exception {
        var ids = new ArrayList<Long>();
        for (int i = 0; i < 25; i++) ids.add(conversation(merchantA, userA, "同一标题", TIME));
        ids.sort(Comparator.reverseOrder());
        var first = list(tokenA, Map.of());
        assertThat(first.get("page").asInt()).isEqualTo(1);
        assertThat(first.get("page_size").asInt()).isEqualTo(20);
        assertThat(first.get("total").asString()).isEqualTo("25");
        assertThat(ids(first)).containsExactlyElementsOf(ids.subList(0, 20));
        var second = list(tokenA, Map.of("page", "2"));
        assertThat(ids(second)).containsExactlyElementsOf(ids.subList(20, 25));
        var custom = list(tokenA, Map.of("page", "+02", "page_size", "005"));
        assertThat(ids(custom)).containsExactlyElementsOf(ids.subList(5, 10));
        var beyond = list(tokenA, Map.of("page", "10000", "page_size", "100"));
        assertThat(beyond.get("page").asInt()).isEqualTo(10000);
        assertThat(beyond.get("items").size()).isZero();
        assertThat(beyond.get("total").asString()).isEqualTo("25");
    }

    @Test
    void updatedTimePrecedesIdAndNullTitleAndUtcMillisecondsArePreserved() throws Exception {
        long newest = conversation(merchantA, userA, null, TIME.plusHours(1));
        long older = conversation(merchantA, userA, "较大 ID 但时间较早", TIME);
        var result = list(tokenA, Map.of());
        assertThat(ids(result)).containsExactly(newest, older);
        var item = result.get("items").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "title", "created_at", "updated_at");
        assertThat(item.get("title").isNull()).isTrue();
        assertThat(item.get("id").isString()).isTrue();
        assertThat(item.get("created_at").asString()).isEqualTo("2026-11-09T05:38:06.692Z");
        assertThat(item.get("updated_at").asString()).isEqualTo("2026-11-09T06:38:06.692Z");
    }

    @Test
    void emptyListIsSuccessfulAndStillExecutesTwoReadQueries() throws Exception {
        var result = list(tokenA, Map.of());
        assertThat(result.get("items").size()).isZero();
        assertThat(result.get("total").asString()).isEqualTo("0");
    }

    @Test
    void bothMerchantAndUserScopeItemsAndTotalIndependently() throws Exception {
        long a = conversation(merchantA, userA, "相同标题", TIME);
        long a2 = conversation(merchantA, userA2, "相同标题", TIME);
        long b = conversation(merchantB, userB, "相同标题", TIME);
        conversation(merchantB, userB, "其他商家的第二条", TIME);
        var own = list(tokenA, Map.of());
        assertThat(ids(own)).containsExactly(a);
        assertThat(own.get("total").asString()).isEqualTo("1");
        var sameMerchant = list(tokenA2, Map.of());
        assertThat(ids(sameMerchant)).containsExactly(a2);
        assertThat(sameMerchant.get("total").asString()).isEqualTo("1");
        var other = list(tokenB, Map.of());
        assertThat(ids(other)).hasSize(2).contains(b).doesNotContain(a, a2);
        assertThat(other.get("total").asString()).isEqualTo("2");
    }

    @Test
    void v12EmptyConversationAppearsWithoutMessagesOrExecutions() throws Exception {
        var response = mvc.perform(post(PATH).header("Authorization", "Bearer " + tokenA).contentType("application/json").content("{}"))
                .andExpect(status().isCreated()).andReturn().getResponse();
        long id = Long.parseLong(json.readTree(response.getContentAsString()).get("data").get("id").asString());
        conversations.put(id, new Owner(merchantA, userA));
        var result = list(tokenA, Map.of());
        assertThat(ids(result)).containsExactly(id);
        assertThat(result.get("items").get(0).get("title").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?",
                Long.class, id, merchantA, userA)).isEqualTo(1L);
        for (String table : List.of("chat_message", "agent_execution")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE merchant_id = ?", Long.class, merchantA)).isZero();
        }
    }

    @Test
    void hundredConversationsStillUseExactlyTwoBusinessQueries() throws Exception {
        for (int i = 0; i < 100; i++) conversation(merchantA, userA, "会话" + i, TIME);
        var result = list(tokenA, Map.of("page_size", "100"));
        assertThat(result.get("items").size()).isEqualTo(100);
        assertThat(result.get("total").asString()).isEqualTo("100");
    }

    @Test
    void countAndPageUseOneSnapshotAcrossTwoIndependentConnections() throws Exception {
        long original = conversation(merchantA, userA, "原会话", TIME);
        probe.afterCount = () -> {
            int reader = probe.operations.get(0).connectionId();
            var executor = resources.pool(1);
            try {
                executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                    int writer = jdbc.execute((ConnectionCallback<Integer>) connection -> System.identityHashCode(connection));
                    assertThat(writer).isNotEqualTo(reader);
                    conversation(merchantA, userA, "并发提交", TIME.plusSeconds(1));
                    return null;
                })).get(3, TimeUnit.SECONDS);
            } catch (Exception failure) { throw new IllegalStateException("第二连接写入失败", failure); }
            finally { resources.stopWorkers(); }
        };
        var result = getData(tokenA, Map.of());
        assertTransaction();
        assertThat(result.get("total").asString()).isEqualTo("1");
        assertThat(ids(result)).containsExactly(original);
        assertThat(list(tokenA, Map.of()).get("total").asString()).isEqualTo("2");
    }

    @Test
    void readSuspendsOuterWriteTransactionAndRestoresItWithoutChangingV12() {
        long id = conversation(merchantA, userA, "原标题", TIME);
        var outer = new TransactionTemplate(transactions);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        outer.execute(status -> {
            jdbc.update("UPDATE conversation SET title = '外层未提交' WHERE id = ? AND merchant_id = ? AND user_id = ?", id, merchantA, userA);
            assertThat(service.list(merchantA, userA, new ConversationListQuery(1, 20)).items().get(0).title()).isEqualTo("原标题");
            assertTransaction();
            assertThat(jdbc.queryForObject("SELECT title FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?", String.class, id, merchantA, userA)).isEqualTo("外层未提交");
            status.setRollbackOnly();
            return null;
        });
        assertThat(jdbc.queryForObject("SELECT title FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?", String.class, id, merchantA, userA)).isEqualTo("原标题");
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant_id", "user_id", "sort", "title", "keyword"})
    void unsupportedQueryCannotSelectAnotherOwnerOrInjectSql(String name) throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA).param(name, "1 OR 1=1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void forgedHeadersCannotOverrideTrustedOwner() throws Exception {
        long own = conversation(merchantA, userA, "本人", TIME);
        conversation(merchantB, userB, "他人", TIME);
        var response = mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA)
                        .header("X-Merchant-ID", merchantB.toString()).header("X-User-ID", userB.toString()))
                .andExpect(status().isOk()).andReturn().getResponse();
        var data = json.readTree(response.getContentAsString()).get("data");
        assertThat(ids(data)).containsExactly(own);
        assertThat(data.get("total").asString()).isEqualTo("1");
        assertTransaction();
    }

    @Test
    void invalidPagingRepeatedQueriesAndGetBodyStopBeforeBusinessSql() throws Exception {
        for (String name : List.of("page", "page_size")) {
            for (String value : List.of("0", "-1", "", " ", "x", "1.5", "2147483648", "1 OR 1=1")) {
                mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA).param(name, value))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
            }
            mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA).param(name, "1", "1"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA).param("page", "10001")).andExpect(status().isBadRequest());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA).param("page_size", "101")).andExpect(status().isBadRequest());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA).content("{}")).andExpect(status().isBadRequest());
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void missingInvalidAndExpiredTokensAndSystemAdminCannotQuery() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).header("Authorization", "Bearer invalid")).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + "A".repeat(43))).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        assertThat(redis.expire(tokenKey(tokenA), Duration.ZERO)).isTrue();
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void revokedSessionCannotQueryAndOtherDeviceRemainsValid() throws Exception {
        String otherDevice = login(users.get(userA).username());
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + tokenA)).andExpect(status().isOk());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA)).andExpect(status().isUnauthorized());
        assertThat(probe.operations).isEmpty();
        list(otherDevice, Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant"})
    void disabledUserOrMerchantIs403BeforeListSql(String target) throws Exception {
        if (target.equals("user")) jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND merchant_id = ?", userA, merchantA);
        else jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ? AND merchant_code = ?", merchantA, merchants.get(merchantA));
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void exactRequestedTokenKeyIsNotRenewedAndConversationIsNotUpdated() throws Exception {
        long id = conversation(merchantA, userA, "只读", TIME);
        String key = tokenKey(tokenA);
        assertThat(redis.expire(key, Duration.ofSeconds(120))).isTrue();
        Long before = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(before).isPositive().isLessThanOrEqualTo(120000L);
        list(tokenA, Map.of());
        assertThat(redis.hasKey(key)).isTrue();
        Long after = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(after).isPositive().isLessThanOrEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT updated_at FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?",
                LocalDateTime.class, id, merchantA, userA)).isEqualTo(TIME);
    }

    @Test
    void redisFailureIs503AndNeverFallsBackToClientIdentity() throws Exception {
        doThrow(new RedisConnectionFailureException("认证依赖故障注入"))
                .when(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<String>>any(), anyList());
        failure503("AUTH_STATE_UNAVAILABLE");
        assertThat(probe.operations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"count", "page"})
    void queryFailureDoesNotReturnPartialData(String phase) throws Exception {
        if (phase.equals("count")) doThrow(new DataAccessResourceFailureException("COUNT 故障注入")).when(mapper).countByOwner(merchantA, userA);
        else doThrow(new DataAccessResourceFailureException("分页故障注入")).when(mapper).findPageByOwner(merchantA, userA, 20, 0L);
        failure503("DATA_SERVICE_UNAVAILABLE");
        if (phase.equals("count")) verify(mapper, never()).findPageByOwner(any(), any(), anyInt(), anyLong());
    }

    @Test
    void transactionStartFailureIs503WithoutAnyListQuery() throws Exception {
        doThrow(new CannotCreateTransactionException("专用只读事务启动故障注入")).when(transactions).getTransaction(any());
        failure503("DATA_SERVICE_UNAVAILABLE");
        assertThat(probe.operations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"countByOwner", "findPageByOwner"})
    void actualJdbcTimeoutCancelsCountOrPageAndReturns503(String method) throws Exception {
        conversation(merchantA, userA, "慢查询样本", TIME);
        probe.delays.put(method, 10);
        long started = System.nanoTime();
        failure503("DATA_SERVICE_UNAVAILABLE");
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(probe.jdbcTimeoutSeen).isTrue();
        assertThat(probe.applied).containsExactly(method);
        assertThat(elapsed).isBetween(3500L, 9500L);
        System.out.println("V13 实际 JDBC 超时：" + method + "，elapsed_ms=" + elapsed + "，HTTP 503，timeouts=" + probe.timeouts);
    }

    @Test
    void countAndPageShareTheRemainingFiveSecondTransactionBudget() throws Exception {
        conversation(merchantA, userA, "共享预算", TIME);
        probe.delays.put("countByOwner", 3);
        probe.delays.put("findPageByOwner", 8);
        long started = System.nanoTime();
        failure503("DATA_SERVICE_UNAVAILABLE");
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(probe.jdbcTimeoutSeen).isTrue();
        assertThat(probe.applied).containsExactlyInAnyOrder("countByOwner", "findPageByOwner");
        assertThat(probe.timeouts).hasSize(2);
        assertThat(probe.timeouts.get(1)).isBetween(1, 2);
        assertThat(elapsed).isBetween(3500L, 9000L);
        System.out.println("V13 共享事务预算：elapsed_ms=" + elapsed + "，timeouts=" + probe.timeouts + "，未逐条重置为 5 秒。");
    }

    @Test
    void explainUsesExistingOwnerIndexesWithoutSchemaChanges() {
        for (int i = 0; i < 40; i++) conversation(merchantA, userA, "执行计划", TIME);
        // 目标拥有者须有选择性；几乎全表同属一人时，全表扫描本身可能是合理计划。
        for (int i = 0; i < 400; i++) conversation(merchantB, userB, "其他归属", TIME);
        for (String select : List.of("SELECT COUNT(*) FROM conversation WHERE merchant_id = ? AND user_id = ?",
                "SELECT id, merchant_id, user_id, title, next_message_seq, created_at, updated_at FROM conversation WHERE merchant_id = ? AND user_id = ? ORDER BY updated_at DESC, id DESC LIMIT 20 OFFSET 0")) {
            var plan = jdbc.queryForMap("EXPLAIN " + select, merchantA, userA);
            assertThat(String.valueOf(plan.get("possible_keys"))).contains("idx_conversation_owner_updated");
            assertThat(plan.get("key")).isNotNull();
            assertThat(String.valueOf(plan.get("type"))).isIn("ref", "range");
            System.out.println("V13 EXPLAIN：type=" + plan.get("type") + "，key=" + plan.get("key") + "，rows=" + plan.get("rows") + "，Extra=" + plan.get("Extra"));
        }
    }

    private JsonNode list(String token, Map<String, String> params) throws Exception {
        probe.reset();
        var result = getData(token, params);
        assertTransaction();
        return result;
    }

    private JsonNode getData(String token, Map<String, String> params) throws Exception {
        var request = get(PATH).header("Authorization", "Bearer " + token);
        params.forEach(request::param);
        var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(envelope.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = envelope.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("items", "page", "page_size", "total");
        assertThat(data.get("total").isString()).isTrue();
        return data;
    }

    private List<Long> ids(JsonNode data) {
        var result = new ArrayList<Long>();
        data.get("items").forEach(item -> result.add(Long.valueOf(item.get("id").asString())));
        return result;
    }

    private void assertTransaction() {
        assertThat(probe.operations).extracting("method").containsExactly("countByOwner", "findPageByOwner");
        assertThat(probe.operations.stream().map(ReadProbe.Observation::connectionId).distinct().count()).isEqualTo(1);
        assertThat(probe.operations).allSatisfy(row -> {
            assertThat(row.isolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
            assertThat(row.readOnly()).isTrue();
            assertThat(row.autoCommit()).isFalse();
        });
        assertThat(probe.timeouts).hasSize(2).allSatisfy(timeout -> assertThat(timeout).isBetween(1, 5));
    }

    private void failure503(String code) throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(code)).andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
    }

    private long conversation(Long merchant, Long user, String title, LocalDateTime updated) {
        long id = insert("INSERT INTO conversation (merchant_id, user_id, title, created_at, updated_at) VALUES (?, ?, ?, ?, ?)", merchant, user, title, TIME, updated);
        conversations.put(id, new Owner(merchant, user));
        return id;
    }

    private long merchant(String code) {
        long id = insert("INSERT INTO merchant (merchant_code, name) VALUES (?, '会话列表测试商家')", code);
        merchants.put(id, code); return id;
    }

    private long user(Long merchant, String username, String role) {
        long id = insert("INSERT INTO sys_user (merchant_id, username, password_hash, display_name, role) VALUES (?, ?, ?, '会话列表测试用户', ?)", merchant, username, passwordHash, role);
        users.put(id, new TestUser(merchant, username)); return id;
    }

    private long insert(String sql, Object... args) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            return statement;
        }, key);
        return key.getKey().longValue();
    }

    private String login(String username) throws Exception {
        String token = json.readTree(mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("username", username, "password", "conversation-read-integration-only"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data").get("access_token").asString();
        tokenKeys.add(tokenKey(token));
        return token;
    }

    private String tokenKey(String token) throws Exception {
        return PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
    }

    private static Map<String, Long> rowCounts(JdbcTemplate jdbc) {
        var result = new TreeMap<String, Long>();
        for (String table : TABLES) result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class));
        return result;
    }

    private static Long keyCount(StringRedisTemplate redis) {
        try (var connection = redis.getConnectionFactory().getConnection()) { return connection.serverCommands().dbSize(); }
    }

    private static void assertNoOwnedKeys(StringRedisTemplate redis) {
        try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) { assertThat(keys.hasNext()).isFalse(); }
    }
}
