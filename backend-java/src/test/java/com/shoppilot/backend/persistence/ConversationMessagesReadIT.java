package com.shoppilot.backend.persistence;

import com.shoppilot.backend.dto.MessageListQuery;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ConversationService;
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
import org.springframework.dao.DataAccessException;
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

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("auth-integration")
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(ConversationMessagesReadIT.ProbeConfig.class)
class ConversationMessagesReadIT {
    @org.junit.jupiter.api.extension.RegisterExtension
    final FixtureCleanup resources = new FixtureCleanup();
    private static final String ROOT = "/api/v1/conversations";
    private static final String PREFIX = "shop-pilot:test:messages:" + UUID.randomUUID() + ":";
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 11, 9, 8, 10, 20, 123_000_000);
    private static final Set<String> TABLES = Set.of("merchant", "sys_user", "product", "orders", "order_item",
            "refund", "conversation", "agent_execution", "chat_message", "knowledge_document");
    private static Map<String, Long> baselineRows;
    private static Long baselineKeys;
    private static String passwordHash;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired MessageProbe probe;
    @Autowired SqlSessionTemplate sqlSessions;
    @Autowired ConversationService service;
    @MockitoSpyBean ConversationMapper mapper;
    @MockitoSpyBean StringRedisTemplate redis;
    @MockitoSpyBean PlatformTransactionManager transactions;
    private record Owner(Long merchant, Long user) { }
    private record ExecutionOwner(Long merchant, Long user, Long conversation) { }
    private record MessageOwner(Long merchant, Long conversation, Long execution) { }
    private record TestUser(Long merchant, String username) { }
    private final Map<Long, String> merchants = new LinkedHashMap<>();
    private final Map<Long, TestUser> users = new LinkedHashMap<>();
    private final Map<Long, Owner> conversations = new ConcurrentHashMap<>();
    private final Map<Long, ExecutionOwner> executions = new ConcurrentHashMap<>();
    private final Map<Long, MessageOwner> messages = new ConcurrentHashMap<>();
    private final Set<String> tokenKeys = new HashSet<>();
    private Long merchantA;
    private Long userA;
    private Long conversationA;
    private Long conversationA2;
    private Long conversationB;
    private String tokenA;
    private String tokenA2;
    private String tokenB;
    private String adminToken;

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeConfig {
        @Bean MessageProbe messageReadProbe() { return new MessageProbe(); }
    }

    /** 只记录会话业务查询；延迟只修改本测试的 JDBC 语句，不进入生产 SQL。 */
    @Intercepts({
            @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
            @Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class})
    })
    public static class MessageProbe implements Interceptor {
        record Observation(String method, int connectionId, int isolation, boolean readOnly, boolean autoCommit) { }
        final List<Observation> operations = new ArrayList<>();
        final List<Integer> timeouts = new ArrayList<>();
        final Map<String, Integer> delays = new HashMap<>();
        final Set<String> applied = new HashSet<>();
        Runnable afterOwner;
        boolean jdbcTimeoutSeen;
        void reset() { operations.clear(); timeouts.clear(); delays.clear(); applied.clear(); afterOwner = null; jdbcTimeoutSeen = false; }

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
                    if (method.equals("findOwnedById") && afterOwner != null) {
                        Runnable callback = afterOwner; afterOwner = null; callback.run();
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
                String owner = method.equals("findOwnedById") ? "WHERE merchant_id = ? AND user_id = ? AND id = ?"
                        : "WHERE m.merchant_id = ? AND m.conversation_id = ? AND c.user_id = ?";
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
        baselineRows = rowCounts(jdbc); baselineKeys = keyCount(redis);
        passwordHash = encoder.encode("message-integration-only");
        System.out.println("V14 专用环境确认：shop_pilot_auth_test、UTC、Redis DB 15；十表基线=" + baselineRows + "，Redis 键数=" + baselineKeys);
    }

    @BeforeEach
    void fixtures() throws Exception {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        String name = "cm" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        merchantA = merchant(name + "a"); long merchantB = merchant(name + "b");
        userA = user(merchantA, name + "a", "MERCHANT_ADMIN");
        long userA2 = user(merchantA, name + "c", "MERCHANT_ADMIN");
        long userB = user(merchantB, name + "b", "MERCHANT_ADMIN");
        user(null, name + "s", "SYSTEM_ADMIN");
        tokenA = login(name + "a"); tokenA2 = login(name + "c"); tokenB = login(name + "b"); adminToken = login(name + "s");
        conversationA = conversation(merchantA, userA);
        conversationA2 = conversation(merchantA, userA2);
        conversationB = conversation(merchantB, userB);
        var real = sqlSessions.getMapper(ConversationMapper.class);
        doAnswer(call -> real.findOwnedById(call.getArgument(0), call.getArgument(1), call.getArgument(2)))
                .when(mapper).findOwnedById(any(), any(), any());
        doAnswer(call -> real.findMessagesByOwner(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4)))
                .when(mapper).findMessagesByOwner(any(), any(), any(), any(), anyInt());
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
            messages.forEach((id, owner) -> resources.attempt("清理本轮 messages id="+id, () -> jdbc.update("DELETE FROM chat_message WHERE id = ? AND merchant_id = ? AND conversation_id = ? AND execution_id = ?", id, owner.merchant(), owner.conversation(), owner.execution())));
            executions.forEach((id, owner) -> resources.attempt("清理本轮 executions id="+id, () -> jdbc.update("DELETE FROM agent_execution WHERE id = ? AND merchant_id = ? AND user_id = ? AND conversation_id = ?", id, owner.merchant(), owner.user(), owner.conversation())));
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
        var after = rowCounts(jdbc); var keys = keyCount(redis);
        assertThat(after).isEqualTo(baselineRows); assertThat(keys).isEqualTo(baselineKeys); assertNoOwnedKeys(redis);
        System.out.println("V14 清理确认：十表结束=" + after + "，Redis 键数=" + keys + "，本轮命名空间无残留。");
    }

    @Test
    void sixtyFiveMessagesLoadLatestThenEarlierWithoutRepeatingBoundaries() throws Exception {
        fill(conversationA, 65);
        var first = history(tokenA, conversationA, Map.of());
        assertSequences(first, 46, 65); assertThat(first.get("next_before_seq_no").asString()).isEqualTo("46");
        assertThat(first.get("has_more").asBoolean()).isTrue();
        var second = history(tokenA, conversationA, Map.of("before_seq_no", "46"));
        assertSequences(second, 26, 45); assertThat(second.get("next_before_seq_no").asString()).isEqualTo("26");
        var third = history(tokenA, conversationA, Map.of("before_seq_no", "26"));
        assertSequences(third, 6, 25); assertThat(third.get("next_before_seq_no").asString()).isEqualTo("6");
        var last = history(tokenA, conversationA, Map.of("before_seq_no", "6"));
        assertSequences(last, 1, 5); assertThat(last.get("has_more").asBoolean()).isFalse();
        assertThat(last.get("next_before_seq_no").isNull()).isTrue();
        System.out.println("V14 65 条翻页验证：46～65 → 26～45 → 6～25 → 1～5，无边界重复，每次两次业务 SQL。");
    }

    @Test
    void v12EmptyConversationIs200WithNullCursorAndTwoQueries() throws Exception {
        var response = mvc.perform(post(ROOT).header("Authorization", "Bearer " + tokenA).contentType("application/json").content("{}"))
                .andExpect(status().isCreated()).andReturn().getResponse();
        long id = Long.parseLong(json.readTree(response.getContentAsString()).get("data").get("id").asString());
        conversations.put(id, new Owner(merchantA, userA));
        var result = history(tokenA, id, Map.of());
        assertThat(result.get("items").size()).isZero();
        assertThat(result.get("has_more").asBoolean()).isFalse();
        assertThat(result.get("next_before_seq_no").isNull()).isTrue();
    }

    @Test
    void gapsNonexistentCursorAndTimestampsDoNotChangeSequenceOrder() throws Exception {
        long exec = execution(conversationA, "SUCCEEDED");
        message(conversationA, exec, 100, "ASSISTANT", "高序号先插入", "COMPLETE", null, TIME.minusDays(1));
        message(conversationA, exec, 1, "USER", "低序号后插入", "COMPLETE", null, TIME.plusDays(1));
        long next = execution(conversationA, "FAILED");
        message(conversationA, next, 10, "USER", "同毫秒", "COMPLETE", null, TIME.plusDays(1));
        assertThat(sequences(history(tokenA, conversationA, Map.of()))).containsExactly(1L, 10L, 100L);
        assertThat(sequences(history(tokenA, conversationA, Map.of("before_seq_no", "50")))).containsExactly(1L, 10L);
        assertThat(sequences(history(tokenA, conversationA, Map.of("before_seq_no", "8")))).containsExactly(1L);
        assertThat(sequences(history(tokenA, conversationA, Map.of("before_seq_no", "1")))).isEmpty();
        assertThat(sequences(history(tokenA, conversationA, Map.of("before_seq_no", Long.toString(Long.MAX_VALUE))))).containsExactly(1L, 10L, 100L);
    }

    @Test
    void minimumAndMaximumPageSizesFetchOnlyOneLookaheadRow() throws Exception {
        fill(conversationA, 120);
        var single = history(tokenA, conversationA, Map.of("page_size", "1"));
        assertSequences(single, 120, 120); assertThat(single.get("next_before_seq_no").asString()).isEqualTo("120");
        var maximum = history(tokenA, conversationA, Map.of("page_size", "100"));
        assertSequences(maximum, 21, 120); assertThat(maximum.get("next_before_seq_no").asString()).isEqualTo("21");
        assertThat(maximum.get("has_more").asBoolean()).isTrue();
        var exact = history(tokenA, conversationA, Map.of("page_size", "100", "before_seq_no", "101"));
        assertSequences(exact, 1, 100); assertThat(exact.get("has_more").asBoolean()).isFalse();
        assertThat(exact.get("next_before_seq_no").isNull()).isTrue();
    }

    @Test
    void sourcesAreHistoricalNullEmptyOrWhitelistedSnapshotsWithoutDocumentQueries() throws Exception {
        long first = execution(conversationA, "SUCCEEDED");
        message(conversationA, first, 1, "USER", "问题", "COMPLETE", null, TIME);
        message(conversationA, first, 2, "ASSISTANT", "无来源", "COMPLETE", null, TIME);
        long second = execution(conversationA, "SUCCEEDED");
        message(conversationA, second, 3, "USER", "问题", "COMPLETE", null, TIME);
        message(conversationA, second, 4, "ASSISTANT", "经营工具回答", "COMPLETE", "[]", TIME);
        long third = execution(conversationA, "PARTIAL");
        message(conversationA, third, 5, "USER", "问题", "COMPLETE", null, TIME);
        message(conversationA, third, 6, "ASSISTANT", "历史回答", "PARTIAL",
                "[{\"document_id\":\"1001\",\"chunk_id\":\"旧片段\",\"original_filename\":\"历史名字😀.md\",\"storage_key\":\"private/test\",\"internal_key\":\"not-public\"}]", TIME);
        var result = history(tokenA, conversationA, Map.of());
        assertThat(result.get("items").get(0).get("sources").isNull()).isTrue();
        assertThat(result.get("items").get(1).get("sources").isNull()).isTrue();
        assertThat(result.get("items").get(3).get("sources").size()).isZero();
        var source = result.get("items").get(5).get("sources").get(0);
        assertThat(source.propertyNames()).containsExactlyInAnyOrder("document_id", "chunk_id", "original_filename", "page", "heading");
        assertThat(source.get("original_filename").asString()).isEqualTo("历史名字😀.md");
        assertThat(source.get("page").isNull()).isTrue(); assertThat(source.get("heading").isNull()).isTrue();
        assertThat(json.writeValueAsString(result)).doesNotContain("private/test", "internal_key", "storage_key", "not-public");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[{}]", "[null]", "[1]", "[{\"document_id\":\"01\",\"chunk_id\":\"x\",\"original_filename\":\"y\"}]",
            "[{\"document_id\":\"1\",\"chunk_id\":\"x\",\"original_filename\":\"y\",\"page\":\"1\"}]"})
    void structurallyInvalidStoredArraysReturnSafe500WithoutWeakeningDdl(String sources) throws Exception {
        long exec = execution(conversationA, "SUCCEEDED");
        message(conversationA, exec, 1, "USER", "问题", "COMPLETE", null, TIME);
        message(conversationA, exec, 2, "ASSISTANT", "回复", "COMPLETE", sources, TIME);
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA)).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR")).andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.message").value("服务内部错误"));
        assertTransaction(2);
    }

    @Test
    void runningFailedPartialAndInterruptedExecutionsDoNotHidePersistedMessages() throws Exception {
        long seq = 1;
        for (String state : List.of("SUCCEEDED", "PARTIAL", "FAILED", "RUNNING", "INTERRUPTED")) {
            long exec = execution(conversationA, state);
            message(conversationA, exec, seq++, "USER", state + " 的问题", "COMPLETE", null, TIME);
            if (!state.equals("FAILED") && !state.equals("RUNNING")) {
                message(conversationA, exec, seq++, "ASSISTANT", state + " 的回复", state.equals("SUCCEEDED") ? "COMPLETE" : "PARTIAL", null, TIME);
            }
        }
        var result = history(tokenA, conversationA, Map.of());
        assertSequences(result, 1, 8);
        assertThat(result.get("items").get(3).get("status").asString()).isEqualTo("PARTIAL");
        assertThat(result.get("items").get(7).get("status").asString()).isEqualTo("PARTIAL");
        for (var item : result.get("items")) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "execution_id", "seq_no", "role", "content", "status", "sources", "created_at");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  保留首尾  ", "中文😀\n\"引号\"\\特殊字符", "长正文"})
    void contentIsPreservedWithoutTrimOrTruncation(String text) throws Exception {
        String content = text.equals("长正文") ? "😀长正文\n".repeat(3000) : text;
        long exec = execution(conversationA, "RUNNING");
        message(conversationA, exec, 1, "USER", content, "COMPLETE", null, TIME);
        var item = history(tokenA, conversationA, Map.of()).get("items").get(0);
        assertThat(item.get("content").asString()).isEqualTo(content);
        assertThat(item.get("created_at").asString()).isEqualTo("2026-11-09T08:10:20.123Z");
        assertThat(item.get("id").isString()).isTrue(); assertThat(item.get("execution_id").isString()).isTrue(); assertThat(item.get("seq_no").isString()).isTrue();
    }

    @Test
    void merchantsAndTwoUsersOfOneMerchantHaveIndependentHistoryAnd404() throws Exception {
        for (long id : List.of(conversationA, conversationA2, conversationB)) fill(id, 2);
        assertSequences(history(tokenA, conversationA, Map.of()), 1, 2);
        assertSequences(history(tokenA2, conversationA2, Map.of()), 1, 2);
        assertSequences(history(tokenB, conversationB, Map.of()), 1, 2);
        for (long id : List.of(conversationA2, conversationB, Long.MAX_VALUE)) {
            probe.reset();
            mvc.perform(get(path(id)).header("Authorization", "Bearer " + tokenA)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
            assertTransaction(1);
        }
    }

    @Test
    void forgedHeadersAndUnsupportedQueriesCannotChangeIdentityOrPaginationProtocol() throws Exception {
        fill(conversationA, 1);
        var response = mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA)
                        .header("X-Merchant-ID", "999").header("X-User-ID", "888"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertSequences(json.readTree(response.getContentAsString()).get("data"), 1, 1); assertTransaction(2);
        for (String name : List.of("merchant_id", "user_id", "page", "offset", "sort", "execution_id")) {
            probe.reset();
            mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA).param(name, "1 OR 1=1"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
            assertThat(probe.operations).isEmpty();
        }
    }

    @Test
    void invalidIdsCursorsSizesDuplicatesBodiesAndProtocolsNeverQueryMessages() throws Exception {
        for (String id : List.of("0", "-1", "+1", "01", "1.0", "abc", "9223372036854775808")) {
            mvc.perform(get(ROOT + "/" + id + "/messages").header("Authorization", "Bearer " + tokenA)).andExpect(status().isBadRequest());
        }
        for (String name : List.of("page_size", "before_seq_no")) {
            for (String value : List.of("0", "-1", "", " ", "abc", "1.0", "9223372036854775808", "1 OR 1=1")) {
                mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA).param(name, value)).andExpect(status().isBadRequest());
            }
            mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA).param(name, "1", "1")).andExpect(status().isBadRequest());
        }
        for (String cursor : List.of("01", "+1")) mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA).param("before_seq_no", cursor)).andExpect(status().isBadRequest());
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA).param("page_size", "101")).andExpect(status().isBadRequest());
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA).content("{}")).andExpect(status().isBadRequest());
        mvc.perform(post(path(conversationA)).header("Authorization", "Bearer " + tokenA)).andExpect(status().isMethodNotAllowed());
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA).accept("application/xml")).andExpect(status().isNotAcceptable());
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void missingInvalidExpiredRevokedTokensAndAdminNeverReachHistorySql() throws Exception {
        mvc.perform(get(path(conversationA))).andExpect(status().isUnauthorized());
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer invalid")).andExpect(status().isUnauthorized());
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + "A".repeat(43))).andExpect(status().isUnauthorized());
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + adminToken)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        assertThat(redis.expire(tokenKey(tokenA), Duration.ZERO)).isTrue();
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + tokenA2)).andExpect(status().isOk());
        mvc.perform(get(path(conversationA2)).header("Authorization", "Bearer " + tokenA2)).andExpect(status().isUnauthorized());
        assertThat(probe.operations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant"})
    void disabledIdentityIs403BeforeOwnerLookup(String target) throws Exception {
        if (target.equals("user")) jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND merchant_id = ?", userA, merchantA);
        else jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ? AND merchant_code = ?", merchantA, merchants.get(merchantA));
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        assertThat(probe.operations).isEmpty();
    }

    @Test
    void historyDoesNotRenewExactTokenKeyOrWriteMessagesAndConversation() throws Exception {
        fill(conversationA, 2);
        var parentBefore = jdbc.queryForMap("SELECT next_message_seq, updated_at FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?", conversationA, merchantA, userA);
        var messagesBefore = jdbc.queryForList("SELECT id, seq_no, content, status, created_at, updated_at FROM chat_message WHERE merchant_id = ? AND conversation_id = ? ORDER BY seq_no", merchantA, conversationA);
        String key = tokenKey(tokenA); assertThat(redis.expire(key, Duration.ofSeconds(120))).isTrue();
        Long before = redis.getExpire(key, TimeUnit.MILLISECONDS); assertThat(before).isPositive().isLessThanOrEqualTo(120000L);
        history(tokenA, conversationA, Map.of());
        assertThat(redis.hasKey(key)).isTrue(); assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isPositive().isLessThanOrEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT next_message_seq, updated_at FROM conversation WHERE id = ? AND merchant_id = ? AND user_id = ?", conversationA, merchantA, userA)).isEqualTo(parentBefore);
        assertThat(jdbc.queryForList("SELECT id, seq_no, content, status, created_at, updated_at FROM chat_message WHERE merchant_id = ? AND conversation_id = ? ORDER BY seq_no", merchantA, conversationA)).isEqualTo(messagesBefore);
    }

    @Test
    void ownerLookupAndMessagesShareSnapshotAcrossTwoConnections() throws Exception {
        fill(conversationA, 2);
        probe.afterOwner = () -> {
            int reader = probe.operations.get(0).connectionId(); var executor = resources.pool(1);
            try {
                executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                    int writer = jdbc.execute((ConnectionCallback<Integer>) connection -> System.identityHashCode(connection));
                    assertThat(writer).isNotEqualTo(reader);
                    long exec = execution(conversationA, "SUCCEEDED");
                    message(conversationA, exec, 3, "USER", "并发提问", "COMPLETE", null, TIME);
                    message(conversationA, exec, 4, "ASSISTANT", "并发回复", "COMPLETE", null, TIME);
                    return null;
                })).get(3, TimeUnit.SECONDS);
            } catch (Exception failure) { throw new IllegalStateException("并发消息夹具失败", failure); }
            finally { resources.stopWorkers(); }
        };
        var current = getData(tokenA, conversationA, Map.of()); assertTransaction(2); assertSequences(current, 1, 2);
        assertSequences(history(tokenA, conversationA, Map.of()), 1, 4);
    }

    @Test
    void historySuspendsOuterWriteAndRestoresIt() {
        fill(conversationA, 1);
        var outer = new TransactionTemplate(transactions); outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        outer.execute(status -> {
            jdbc.update("UPDATE chat_message SET content = '外层未提交' WHERE merchant_id = ? AND conversation_id = ? AND seq_no = 1", merchantA, conversationA);
            assertThat(service.messages(merchantA, userA, conversationA, new MessageListQuery(20, null)).items().get(0).content()).isEqualTo("消息1");
            assertTransaction(2);
            assertThat(jdbc.queryForObject("SELECT content FROM chat_message WHERE merchant_id = ? AND conversation_id = ? AND seq_no = 1", String.class, merchantA, conversationA)).isEqualTo("外层未提交");
            status.setRollbackOnly(); return null;
        });
        assertThat(jdbc.queryForObject("SELECT content FROM chat_message WHERE merchant_id = ? AND conversation_id = ? AND seq_no = 1", String.class, merchantA, conversationA)).isEqualTo("消息1");
    }

    @Test
    void duplicateSequencesRolesAndForeignExecutionAreRejectedByExistingConstraints() {
        long exec = execution(conversationA, "SUCCEEDED"); message(conversationA, exec, 1, "USER", "原记录", "COMPLETE", null, TIME);
        long other = execution(conversationA, "SUCCEEDED");
        assertThatThrownBy(() -> message(conversationA, other, 1, "USER", "重复序号", "COMPLETE", null, TIME)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> message(conversationA, exec, 2, "USER", "重复角色", "COMPLETE", null, TIME)).isInstanceOf(DataAccessException.class);
        long foreign = execution(conversationB, "SUCCEEDED");
        assertThatThrownBy(() -> message(conversationA, foreign, 3, "ASSISTANT", "错误归属", "COMPLETE", null, TIME)).isInstanceOf(DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id = ? AND conversation_id = ?", Long.class, merchantA, conversationA)).isEqualTo(1L);
    }

    @Test
    void redisFailureIs503WithoutHistorySql() throws Exception {
        doThrow(new RedisConnectionFailureException("认证状态故障注入")).when(redis)
                .execute(org.mockito.ArgumentMatchers.<RedisScript<String>>any(), anyList());
        failure503("AUTH_STATE_UNAVAILABLE"); assertThat(probe.operations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner", "messages", "begin"})
    void databaseFailuresNeverBecomeEmptyHistory(String phase) throws Exception {
        if (phase.equals("owner")) doThrow(new DataAccessResourceFailureException("归属查询故障注入")).when(mapper).findOwnedById(merchantA, userA, conversationA);
        if (phase.equals("messages")) doThrow(new DataAccessResourceFailureException("消息查询故障注入")).when(mapper).findMessagesByOwner(merchantA, userA, conversationA, null, 21);
        if (phase.equals("begin")) doThrow(new CannotCreateTransactionException("事务启动故障注入")).when(transactions).getTransaction(any());
        failure503("DATA_SERVICE_UNAVAILABLE");
        if (phase.equals("owner")) verify(mapper, never()).findMessagesByOwner(any(), any(), any(), any(), anyInt());
        if (phase.equals("begin")) assertThat(probe.operations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"findOwnedById", "findMessagesByOwner"})
    void actualJdbcTimeoutCancelsOwnerOrMessageQueryAs503(String method) throws Exception {
        fill(conversationA, 1); probe.delays.put(method, 10); long started = System.nanoTime(); failure503("DATA_SERVICE_UNAVAILABLE");
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(probe.jdbcTimeoutSeen).isTrue(); assertThat(probe.applied).containsExactly(method);
        assertThat(elapsed).isBetween(3500L, 9500L);
        System.out.println("V14 实际 JDBC 超时：" + method + "，elapsed_ms=" + elapsed + "，HTTP 503，timeouts=" + probe.timeouts);
    }

    @Test
    void bothQueriesShareRemainingFiveSecondBudget() throws Exception {
        fill(conversationA, 1); probe.delays.put("findOwnedById", 3); probe.delays.put("findMessagesByOwner", 8);
        long started = System.nanoTime(); failure503("DATA_SERVICE_UNAVAILABLE"); long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(probe.jdbcTimeoutSeen).isTrue(); assertThat(probe.applied).containsExactlyInAnyOrder("findOwnedById", "findMessagesByOwner");
        assertThat(probe.timeouts).hasSize(2); assertThat(probe.timeouts.get(1)).isBetween(1, 2); assertThat(elapsed).isBetween(3500L, 9000L);
        System.out.println("V14 共享事务预算：elapsed_ms=" + elapsed + "，timeouts=" + probe.timeouts);
    }

    @Test
    void explainInitialAndCursorQueriesUseExistingSequenceIndexWithoutHints() {
        fill(conversationA, 40); fill(conversationB, 400);
        var statement = sqlSessions.getConfiguration().getMappedStatement(ConversationMapper.class.getName() + ".findMessagesByOwner");
        for (boolean cursor : new boolean[]{false, true}) {
            var params = new HashMap<String, Object>();
            params.putAll(Map.of("merchantId", merchantA, "userId", userA, "conversationId", conversationA, "fetchLimit", 21));
            params.put("beforeSeqNo", cursor ? 31L : null);
            var bound = statement.getBoundSql(params);
            Object[] values = bound.getParameterMappings().stream().map(p -> params.get(p.getProperty())).toArray();
            var plans = jdbc.queryForList("EXPLAIN " + bound.getSql(), values);
            var plan = plans.stream().filter(row -> "m".equals(row.get("table"))).findFirst().orElseThrow();
            assertThat(plan.get("key")).isEqualTo("uk_message_conversation_seq");
            assertThat(String.valueOf(plan.get("type"))).isIn("ref", "range");
            assertThat(String.valueOf(plan.get("Extra"))).doesNotContain("filesort");
            System.out.println("V14 EXPLAIN：cursor=" + cursor + "，type=" + plan.get("type") + "，key=" + plan.get("key") + "，rows=" + plan.get("rows") + "，Extra=" + plan.get("Extra"));
        }
    }

    private JsonNode history(String token, long id, Map<String, String> params) throws Exception {
        probe.reset(); var result = getData(token, id, params); assertTransaction(2); return result;
    }

    private JsonNode getData(String token, long id, Map<String, String> params) throws Exception {
        var request = get(path(id)).header("Authorization", "Bearer " + token); params.forEach(request::param);
        var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(envelope.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = envelope.get("data"); assertThat(data.propertyNames()).containsExactlyInAnyOrder("items", "page_size", "has_more", "next_before_seq_no");
        assertThat(data.get("page_size").isIntegralNumber()).isTrue(); assertThat(data.get("has_more").isBoolean()).isTrue();
        return data;
    }

    private void assertTransaction(int count) {
        assertThat(probe.operations).extracting("method").containsExactlyElementsOf(count == 1 ? List.of("findOwnedById") : List.of("findOwnedById", "findMessagesByOwner"));
        assertThat(probe.operations.stream().map(MessageProbe.Observation::connectionId).distinct().count()).isEqualTo(1);
        assertThat(probe.operations).allSatisfy(row -> {
            assertThat(row.isolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ); assertThat(row.readOnly()).isTrue(); assertThat(row.autoCommit()).isFalse();
        });
        assertThat(probe.timeouts).hasSize(count).allSatisfy(timeout -> assertThat(timeout).isBetween(1, 5));
    }

    private void assertSequences(JsonNode data, long start, long end) {
        assertThat(sequences(data)).containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(start, end).boxed().toList());
    }

    private List<Long> sequences(JsonNode data) {
        var result = new ArrayList<Long>(); data.get("items").forEach(item -> result.add(Long.valueOf(item.get("seq_no").asString()))); return result;
    }

    private void failure503(String code) throws Exception {
        mvc.perform(get(path(conversationA)).header("Authorization", "Bearer " + tokenA)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
    }

    private String path(long id) { return ROOT + "/" + id + "/messages"; }

    private void fill(long conversation, int count) {
        long exec = 0;
        for (long seq = 1; seq <= count; seq++) {
            if (seq % 2 == 1) exec = execution(conversation, "SUCCEEDED");
            message(conversation, exec, seq, seq % 2 == 1 ? "USER" : "ASSISTANT", "消息" + seq, "COMPLETE", null, TIME);
        }
    }

    private long conversation(Long merchant, Long user) {
        long id = insert("INSERT INTO conversation (merchant_id, user_id) VALUES (?, ?)", merchant, user);
        conversations.put(id, new Owner(merchant, user)); return id;
    }

    private long execution(long conversation, String status) {
        var owner = conversations.get(conversation);
        long id = insert("INSERT INTO agent_execution (merchant_id, user_id, conversation_id, client_request_id, request_id, status, started_at, deadline_at, finished_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                owner.merchant(), owner.user(), conversation, UUID.randomUUID().toString(), UUID.randomUUID().toString(), status, TIME, TIME.plusMinutes(2), status.equals("RUNNING") ? null : TIME.plusSeconds(30));
        executions.put(id, new ExecutionOwner(owner.merchant(), owner.user(), conversation)); return id;
    }

    private long message(long conversation, long exec, long seq, String role, String content, String status, String sources, LocalDateTime created) {
        var owner = conversations.get(conversation);
        long id = insert("INSERT INTO chat_message (merchant_id, conversation_id, execution_id, seq_no, role, content, status, sources, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                owner.merchant(), conversation, exec, seq, role, content, status, sources, created, created);
        messages.put(id, new MessageOwner(owner.merchant(), conversation, exec));
        jdbc.update("UPDATE conversation SET next_message_seq = GREATEST(next_message_seq, ?) WHERE id = ? AND merchant_id = ? AND user_id = ?", seq + 1, conversation, owner.merchant(), owner.user());
        return id;
    }

    private long merchant(String code) {
        long id = insert("INSERT INTO merchant (merchant_code, name) VALUES (?, '历史消息测试商家')", code); merchants.put(id, code); return id;
    }

    private long user(Long merchant, String username, String role) {
        long id = insert("INSERT INTO sys_user (merchant_id, username, password_hash, display_name, role) VALUES (?, ?, ?, '历史消息测试用户', ?)", merchant, username, passwordHash, role);
        users.put(id, new TestUser(merchant, username)); return id;
    }

    private long insert(String sql, Object... args) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]); return statement;
        }, key);
        return key.getKey().longValue();
    }

    private String login(String username) throws Exception {
        String token = json.readTree(mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("username", username, "password", "message-integration-only"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data").get("access_token").asString();
        tokenKeys.add(tokenKey(token)); return token;
    }

    private String tokenKey(String token) throws Exception {
        return PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
    }

    private static Map<String, Long> rowCounts(JdbcTemplate jdbc) {
        var result = new TreeMap<String, Long>(); for (String table : TABLES) result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class)); return result;
    }

    private static Long keyCount(StringRedisTemplate redis) {
        try (var connection = redis.getConnectionFactory().getConnection()) { return connection.serverCommands().dbSize(); }
    }

    private static void assertNoOwnedKeys(StringRedisTemplate redis) {
        try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) { assertThat(keys.hasNext()).isFalse(); }
    }
}
