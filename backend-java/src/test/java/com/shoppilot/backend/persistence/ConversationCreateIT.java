package com.shoppilot.backend.persistence;

import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.ConversationMapper;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.*;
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
@Import(ConversationCreateIT.ProbeConfig.class)
class ConversationCreateIT {
    @org.junit.jupiter.api.extension.RegisterExtension
    final FixtureCleanup resources = new FixtureCleanup();
    private static final String PATH = "/api/v1/conversations";
    private static final String PREFIX = "shop-pilot:test:conversation:" + UUID.randomUUID() + ":";
    private static final Set<String> TABLES = Set.of("merchant", "sys_user", "product", "orders", "order_item",
            "refund", "conversation", "agent_execution", "chat_message", "knowledge_document");
    private static Map<String, Long> baselineRows;
    private static Long baselineKeys;
    private static String passwordHash;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired WriteProbe probe;
    @Autowired SqlSessionTemplate sqlSessions;
    @MockitoSpyBean ConversationMapper mapper;
    @MockitoSpyBean StringRedisTemplate redis;
    private ConversationMapper realMapper;
    private record Owner(Long merchant, Long user) { }
    private record TestUser(Long merchant, String username) { }
    private final Map<Long, String> merchants = new LinkedHashMap<>();
    private final Map<Long, TestUser> users = new LinkedHashMap<>();
    private final Map<Long, Owner> conversations = new ConcurrentHashMap<>();
    private final Set<String> tokenKeys = ConcurrentHashMap.newKeySet();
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
        @Bean WriteProbe conversationWriteProbe() { return new WriteProbe(); }
    }

    /** 只观察会话 Mapper；延迟仅注入测试 JDBC 语句，不进入生产 SQL。 */
    @Intercepts({
            @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}),
            @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
            @Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class})
    })
    public static class WriteProbe implements Interceptor {
        record Observation(String method, boolean readOnly, boolean autoCommit) { }
        final List<Observation> operations = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> timeouts = Collections.synchronizedList(new ArrayList<>());
        final Map<String, Integer> delays = new ConcurrentHashMap<>();
        final Set<String> applied = ConcurrentHashMap.newKeySet();
        volatile boolean jdbcTimeoutSeen;

        void reset() { operations.clear(); timeouts.clear(); delays.clear(); applied.clear(); jdbcTimeoutSeen = false; }

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            if (invocation.getTarget() instanceof Executor executor) {
                var mapped = (MappedStatement) invocation.getArgs()[0];
                if (mapped.getId().startsWith(ConversationMapper.class.getName() + ".")) {
                    var connection = executor.getTransaction().getConnection();
                    operations.add(new Observation(mapped.getId().substring(mapped.getId().lastIndexOf('.') + 1),
                            connection.isReadOnly(), connection.getAutoCommit()));
                }
                try { return invocation.proceed(); }
                catch (Throwable failure) {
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
            Integer seconds = delays.remove(method);
            if (seconds != null) {
                var bound = handler.getBoundSql();
                String sql = bound.getSql();
                if (method.equals("insert")) {
                    assertThat(sql).contains("VALUES (?, ?, ?)");
                    sql = sql.replace("VALUES (?, ?, ?)", "VALUES (?, ?, IF(SLEEP(" + seconds + ") = 0, ?, NULL))");
                } else {
                    sql += " AND SLEEP(" + seconds + ") = 0";
                }
                SystemMetaObject.forObject(bound).setValue("sql", sql);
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
        passwordHash = encoder.encode("conversation-integration-only");
        System.out.println("V12 专用环境确认：shop_pilot_auth_test、UTC、Redis DB 15。");
    }

    @BeforeEach
    void fixtures() throws Exception {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        String name = "cv" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        merchantA = merchant(name + "a");
        merchantB = merchant(name + "b");
        userA = user(merchantA, name + "a", "MERCHANT_ADMIN");
        userA2 = user(merchantA, name + "c", "MERCHANT_ADMIN");
        userB = user(merchantB, name + "b", "MERCHANT_ADMIN");
        user(null, name + "s", "SYSTEM_ADMIN");
        tokenA = login(name + "a");
        tokenA2 = login(name + "c");
        tokenB = login(name + "b");
        adminToken = login(name + "s");
        realMapper = sqlSessions.getMapper(ConversationMapper.class);
        doAnswer(call -> {
            Conversation row = call.getArgument(0);
            try { return realMapper.insert(row); }
            finally {
                if (row.getId() != null) conversations.put(row.getId(), new Owner(row.getMerchantId(), row.getUserId()));
            }
        }).when(mapper).insert(any());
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
            conversations.forEach((id, owner) -> resources.attempt("清理本轮 conversations id="+id, () -> jdbc.update("DELETE FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?",
                    id, owner.merchant(), owner.user())));
            users.forEach((id, owner) -> resources.attempt("清理本轮 users id="+id, () -> jdbc.update("DELETE FROM sys_user WHERE id = ? AND username = ? AND merchant_id <=> ?", id, owner.username(), owner.merchant())));
            merchants.forEach((id, code) -> resources.attempt("清理本轮商家 id="+id, () -> jdbc.update("DELETE FROM merchant WHERE id = ? AND merchant_code = ?", id, code)));
            resources.attempt("检查数据库残留", () -> assertThat(rowCounts(jdbc)).isEqualTo(baselineRows));
        }
        resources.attempt("检查 Redis 键数", () -> assertThat(keyCount(redis)).isEqualTo(baselineKeys));
    }

    @AfterAll
    static void verifyCleanup(@Autowired JdbcTemplate jdbc, @Autowired StringRedisTemplate redis) {
        if (baselineRows == null) return;
        assertThat(rowCounts(jdbc)).isEqualTo(baselineRows);
        assertThat(keyCount(redis)).isEqualTo(baselineKeys);
        assertNoOwnedKeys(redis);
        System.out.println("V12 清理确认：十表行数、DB 15 键数恢复，本轮命名空间无残留。");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"title\":null}", "{\"title\":\"  本周分析  \"}"})
    void createsOnlyOneEmptyConversationWithDatabaseDefaultsAndUtcTimes(String body) throws Exception {
        var before = databaseNow();
        var data = created(tokenA, body);
        var after = databaseNow();
        long id = Long.parseLong(data.get("id").asString());
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("id", "title", "created_at", "updated_at");
        var row = mapper.findOwnedById(merchantA, userA, id);
        assertThat(row.getNextMessageSeq()).isEqualTo(1L);
        assertThat(row.getCreatedAt()).isBetween(before, after);
        assertThat(row.getUpdatedAt()).isEqualTo(row.getCreatedAt());
        assertThat(data.get("created_at").asString()).matches(".*\\.\\d{3}Z");
        assertThat(Instant.parse(data.get("created_at").asString())).isEqualTo(row.getCreatedAt());
        assertThat(row.getTitle()).isEqualTo(body.contains("本周") ? "本周分析" : null);
        // 去掉测试自身的回读，只核对接口的一次 INSERT 和一次 SELECT。
        assertThat(probe.operations).extracting("method").containsExactly("insert", "findOwnedById", "findOwnedById");
        assertThat(rowCounts(jdbc).get("chat_message")).isEqualTo(baselineRows.get("chat_message"));
        assertThat(rowCounts(jdbc).get("agent_execution")).isEqualTo(baselineRows.get("agent_execution"));
    }

    @Test
    void acceptsTwoHundredEmojiCodePointsAndStripWithoutTruncation() throws Exception {
        String title = "😀".repeat(200);
        var data = created(tokenA, json.writeValueAsString(Map.of("title", " \u3000" + title + "\n")));
        assertThat(data.get("title").asString()).isEqualTo(title).hasSize(400);
        assertOneWriteAndRead();
        assertThat(jdbc.queryForObject("SELECT CHAR_LENGTH(title) FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?",
                Integer.class, Long.valueOf(data.get("id").asString()), merchantA, userA)).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \u3000\n", "a", "中", "😀"})
    void rejectsBlankOrTwoHundredAndOneCodePointsWithoutWriting(String part) throws Exception {
        String title = part.isBlank() ? part : part.repeat(201);
        mvc.perform(post(PATH).header("Authorization", "Bearer " + tokenA).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("title", title))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void ownershipIsolatesMerchantsAndTwoUsersOfTheSameMerchant() throws Exception {
        long a = Long.parseLong(created(tokenA, "{}").get("id").asString());
        long a2 = Long.parseLong(created(tokenA2, "{}").get("id").asString());
        long b = Long.parseLong(created(tokenB, "{}").get("id").asString());
        assertThat(mapper.findOwnedById(merchantA, userA, a)).isNotNull();
        assertThat(mapper.findOwnedById(merchantA, userA2, a2)).isNotNull();
        assertThat(mapper.findOwnedById(merchantB, userB, b)).isNotNull();
        assertThat(mapper.findOwnedById(merchantA, userA2, a)).isNull();
        assertThat(mapper.findOwnedById(merchantB, userB, a)).isNull();
        assertThat(mapper.findOwnedById(merchantA, userA, b)).isNull();
    }

    @Test
    void forgedHeadersDoNotChangeIdentityAndForbiddenFieldsNeverWrite() throws Exception {
        var response = mvc.perform(post(PATH).header("Authorization", "Bearer " + tokenA).header("X-Merchant-ID", merchantB)
                        .header("X-User-ID", userB).contentType("application/json").content("{}"))
                .andExpect(status().isCreated()).andReturn().getResponse();
        long id = Long.parseLong(json.readTree(response.getContentAsString()).get("data").get("id").asString());
        assertThat(mapper.findOwnedById(merchantA, userA, id)).isNotNull();
        probe.reset();
        for (String field : List.of("merchant_id", "user_id", "id", "next_message_seq")) {
            mvc.perform(post(PATH).header("Authorization", "Bearer " + tokenA).contentType("application/json")
                            .content(json.writeValueAsString(Map.of(field, 999))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        }
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void repeatedAndConcurrentSameTitleRequestsProduceIndependentIdsWithFixedSqlCount() throws Exception {
        var first = created(tokenA, "{\"title\":\"同标题\"}");
        assertOneWriteAndRead();
        probe.reset();
        var second = created(tokenA, "{\"title\":\"同标题\"}");
        assertOneWriteAndRead();
        assertThat(second.get("id").asString()).isNotEqualTo(first.get("id").asString());
        probe.reset();
        var executor = resources.pool(2);
        try {
            var left = executor.submit(() -> created(tokenA, "{\"title\":\"同标题\"}").get("id").asString());
            var right = executor.submit(() -> created(tokenA, "{\"title\":\"同标题\"}").get("id").asString());
            assertThat(left.get(15, TimeUnit.SECONDS)).isNotEqualTo(right.get(15, TimeUnit.SECONDS));
        } finally { resources.stopWorkers(); }
        assertThat(probe.operations).filteredOn(row -> row.method().equals("insert")).hasSize(2);
        assertThat(probe.operations).filteredOn(row -> row.method().equals("findOwnedById")).hasSize(2);
        assertThat(ownCount()).isEqualTo(4L);
    }

    @Test
    void missingInvalidExpiredTokenAndSystemAdminNeverWrite() throws Exception {
        mvc.perform(post(PATH).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        mvc.perform(post(PATH).header("Authorization", "Bearer " + "A".repeat(43)).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(PATH).header("Authorization", "Bearer " + adminToken).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        assertThat(redis.expire(tokenKey(tokenA), Duration.ZERO)).isTrue();
        mvc.perform(post(PATH).header("Authorization", "Bearer " + tokenA).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        assertThat(probe.operations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant"})
    void disabledAccountOrMerchantIs403BeforeInsert(String target) throws Exception {
        if (target.equals("user")) jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND merchant_id = ?", userA, merchantA);
        else jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ?", merchantA);
        mvc.perform(post(PATH).header("Authorization", "Bearer " + tokenA).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void redisFailureIs503AndDoesNotReachDatabaseWrite() throws Exception {
        doThrow(new RedisConnectionFailureException("会话认证故障注入"))
                .when(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<String>>any(), anyList());
        failure503("AUTH_STATE_UNAVAILABLE");
        assertThat(probe.operations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"insert", "read"})
    void databaseInsertOrReadFailureRollsBackTheWholeCreate(String phase) throws Exception {
        if (phase.equals("insert")) doThrow(new DataAccessResourceFailureException("插入故障注入")).when(mapper).insert(any());
        else doThrow(new DataAccessResourceFailureException("回读故障注入")).when(mapper).findOwnedById(eq(merchantA), eq(userA), anyLong());
        failure503("DATA_SERVICE_UNAVAILABLE");
        assertThat(ownCount()).isZero();
        verify(mapper).insert(any());
    }

    @Test
    void failureBeforeCommitRollsBackAndNeverReturns201() throws Exception {
        doAnswer(call -> {
            var row = realMapper.findOwnedById(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) { throw new DataAccessResourceFailureException("提交前数据服务故障注入"); }
            });
            return row;
        }).when(mapper).findOwnedById(eq(merchantA), eq(userA), anyLong());
        failure503("DATA_SERVICE_UNAVAILABLE");
        assertThat(ownCount()).isZero();
    }

    @Test
    void commitAcknowledgementFailureCanLeaveOneRowAndMustNotRetry() throws Exception {
        doAnswer(call -> {
            var row = realMapper.findOwnedById(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { throw new TransactionSystemException("提交后确认故障注入"); }
            });
            return row;
        }).when(mapper).findOwnedById(eq(merchantA), eq(userA), anyLong());
        failure503("DATA_SERVICE_UNAVAILABLE");
        assertThat(ownCount()).isEqualTo(1L);
        verify(mapper).insert(any());
        assertOneWriteAndRead();
    }

    @ParameterizedTest
    @ValueSource(strings = {"insert", "findOwnedById"})
    void actualSlowJdbcOperationsAreCancelledAs503AndRollback(String phase) throws Exception {
        probe.delays.put(phase, 10);
        long started = System.nanoTime();
        failure503("DATA_SERVICE_UNAVAILABLE");
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(probe.applied).contains(phase);
        assertThat(elapsed).isBetween(1000L, 9500L);
        assertThat(probe.jdbcTimeoutSeen).isTrue();
        assertThat(probe.timeouts).allSatisfy(timeout -> assertThat(timeout).isBetween(1, 5));
        assertThat(ownCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
        System.out.println("V12 实际 SQL 超时：phase=" + phase + ", elapsed_ms=" + elapsed + ", JDBC=" + probe.timeouts);
    }

    @Test
    void insertAndReadShareTheRemainingTransactionBudget() throws Exception {
        probe.delays.put("insert", 3);
        probe.delays.put("findOwnedById", 10);
        long started = System.nanoTime();
        failure503("DATA_SERVICE_UNAVAILABLE");
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(probe.applied).containsExactlyInAnyOrder("insert", "findOwnedById");
        assertThat(probe.timeouts).hasSize(2);
        assertThat(probe.timeouts.get(1)).isBetween(1, 3);
        assertThat(elapsed).isBetween(4000L, 9500L);
        assertThat(probe.jdbcTimeoutSeen).isTrue();
        assertThat(ownCount()).isZero();
        System.out.println("V12 共享事务预算：elapsed_ms=" + elapsed + ", JDBC=" + probe.timeouts);
    }

    @Test
    void delayedCommitCannotBeHardCancelledAndBudgetFailureDoesNotDeleteCommittedRow() throws Exception {
        doAnswer(call -> {
            var row = realMapper.findOwnedById(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) {
                    try { Thread.sleep(5200); }
                    catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new IllegalStateException(exception); }
                }
            });
            return row;
        }).when(mapper).findOwnedById(eq(merchantA), eq(userA), anyLong());
        long started = System.nanoTime();
        failure503("DATA_SERVICE_UNAVAILABLE");
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsed).isGreaterThanOrEqualTo(5200L);
        assertThat(ownCount()).isEqualTo(1L);
        verify(mapper).insert(any());
        System.out.println("V12 提交阶段边界验证：响应 elapsed_ms=" + elapsed + "，已提交一行，未重试；不能宣称 5 秒硬取消。");
    }

    private JsonNode created(String token, String body) throws Exception {
        var response = mvc.perform(post(PATH).header("Authorization", "Bearer " + token).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        return envelope.get("data");
    }

    private void failure503(String code) throws Exception {
        mvc.perform(post(PATH).header("Authorization", "Bearer " + tokenA).contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
    }

    private void assertOneWriteAndRead() {
        assertThat(probe.operations).extracting("method").containsExactly("insert", "findOwnedById");
        assertThat(probe.operations).allSatisfy(row -> {
            assertThat(row.autoCommit()).isFalse();
            assertThat(row.readOnly()).isFalse();
        });
        assertThat(probe.timeouts).hasSize(2).allSatisfy(timeout -> assertThat(timeout).isBetween(1, 5));
    }

    private long ownCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM conversation WHERE merchant_id = ? AND user_id = ?", Long.class, merchantA, userA);
    }

    private long merchant(String code) {
        long id = insert("INSERT INTO merchant (merchant_code, name) VALUES (?, '会话测试商家')", code);
        merchants.put(id, code); return id;
    }

    private long user(Long merchant, String username, String role) {
        long id = insert("INSERT INTO sys_user (merchant_id, username, password_hash, display_name, role) VALUES (?, ?, ?, '会话测试用户', ?)", merchant, username, passwordHash, role);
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
                        .content(json.writeValueAsString(Map.of("username", username, "password", "conversation-integration-only"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data").get("access_token").asString();
        tokenKeys.add(tokenKey(token));
        return token;
    }

    private String tokenKey(String token) throws Exception {
        return PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    }

    private Instant databaseNow() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static Map<String, Long> rowCounts(JdbcTemplate jdbc) {
        var result = new HashMap<String, Long>();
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
