package com.shoppilot.backend.persistence;

import com.shoppilot.backend.BackendJavaApplication;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.mapper.SysUserMapper;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.ExecutionRecoveryService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.service.LoginSessionService;
import com.zaxxer.hikari.HikariDataSource;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.protocol.CommandType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

import static com.shoppilot.backend.persistence.ExecutionFixture.expect;
import static com.shoppilot.backend.persistence.ExecutionFixture.utc;
import static com.shoppilot.backend.persistence.ExecutionFixture.verifyDatabaseTarget;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "phase07.redis.fault", matches = "true")
@ActiveProfiles("auth-integration")
@SpringBootTest(classes = {BackendJavaApplication.class, ExecutionRedisRevokeFaultIT.IsolatedRedis.class},
        properties = {"execution.recovery.enabled=false", "execution.agent.runtime.enabled=false", "spring.sql.init.mode=never"})
class ExecutionRedisRevokeFaultIT {
    @RegisterExtension final FixtureCleanup cleanup = new FixtureCleanup();
    @Autowired HikariDataSource dataSource;
    @Autowired JdbcTemplate jdbc;
    @Autowired AgentExecutionMapper executionMapper;
    @Autowired ChatMessageMapper messageMapper;
    @Autowired ConversationMapper conversations;
    @Autowired SysUserMapper users;
    @Autowired PasswordEncoder encoder;
    @Autowired Clock clock;
    @Autowired JsonMapper json;
    @Autowired PlatformTransactionManager manager;
    @Autowired LettuceConnectionFactory redisFactory;
    private Map<String, Long> baseline;
    private String fixtureName;
    private long merchant, user, conversation;

    @Test
    @Timeout(45)
    void isolatedRedisDeniesLuaDeleteWithoutChangingTheCommittedFinish() {
        var target = target();
        assertThat(redisFactory.getHostName()).isEqualTo(target.getHostName());
        assertThat(redisFactory.getPort()).isEqualTo(target.getPort());
        assertThat(redisFactory.getDatabase()).isEqualTo(target.getDatabase());
        var address = RedisURI.Builder.redis(target.getHostName(), target.getPort()).withDatabase(target.getDatabase())
                .withTimeout(Duration.ofSeconds(5))
                .withAuthentication(target.getUsername(), required("PHASE07_REDIS_ADMIN_PASSWORD"));
        String namespace = "shop-pilot:test:revoke:" + UUID.randomUUID() + ":";
        String appUser = "revoke-" + UUID.randomUUID();
        String appKey = UUID.randomUUID().toString() + UUID.randomUUID();
        var appConfig = target();
        appConfig.setUsername(appUser);
        appConfig.setPassword(RedisPassword.of(appKey));
        var cleanupKeys = new ArrayList<String>();
        try (var client = RedisClient.create(address.build()); var connection = client.connect()) {
            var admin = connection.sync();
            // 在任何写操作前核对服务端实例身份和所有逻辑库的空基线。
            String server = admin.info("server");
            assertThat(server.lines().filter(line -> line.startsWith("run_id:"))
                    .map(line -> line.substring(7)).findFirst().orElseThrow()).isEqualTo(required("PHASE07_REDIS_RUN_ID"));
            assertThat(admin.info("keyspace").lines().noneMatch(line -> line.matches("^db[0-9]+:.*"))).isTrue();
            assertThat(admin.dbsize()).isZero();
            assertThat(admin.aclUsers()).doesNotContain(appUser);
            setupDatabase();
            var rules = new AclSetuserArgs().on().addPassword(appKey).keyPattern(namespace + "*");
            for (var command : new CommandType[]{CommandType.AUTH, CommandType.HELLO, CommandType.PING,
                    CommandType.SELECT, CommandType.CLIENT, CommandType.GET, CommandType.SET, CommandType.PTTL,
                    CommandType.EXISTS, CommandType.EVAL, CommandType.EVALSHA, CommandType.DEL}) {
                rules.addCommand(command);
            }
            assertThat(admin.aclSetuser(appUser, rules)).isEqualTo("OK");
            var factory = connectionFactory(appConfig);
            try {
                factory.afterPropertiesSet();
                var isolated = new StringRedisTemplate(factory);
                var random = new SecureRandom();
                var login = new LoginSessionService(isolated, json, random, namespace + "login:");
                var principalAuth = new LoginAuthenticationService(login, users);
                var grantStore = new ExecutionGrantService(isolated, json, random, clock, principalAuth, executionMapper,
                        namespace + "grant:", namespace + "reverse:", namespace + "login:");
                var executions = new AgentExecutionService(conversations, executionMapper, messageMapper,
                        principalAuth, grantStore, clock, json, manager);
                var recovery = new ExecutionRecoveryService(executionMapper, executions, clock, false);
                var session = login.create(users.findById(user), clock.instant());
                cleanupKeys.add(session.key());
                var identity = ExecutionIdentity.from(principalAuth.authenticate(session.token()), login.readIdentity(session.token()));
                var run = executions.start(identity, new StartExecutionCommand(conversation, "redis-server-noperm", "故障验收"));
                var row = run.execution();
                long id = row.getId();
                String raw = run.grant().raw();
                String forward = namespace + "grant:" + ExecutionGrantService.digest(raw);
                String reverse = namespace + "reverse:" + id;
                cleanupKeys.add(forward);
                cleanupKeys.add(reverse);
                assertThat(admin.exists(forward, reverse)).isEqualTo(2L);
                String stored = admin.get(forward);
                String digest = admin.get(reverse);
                assertThat(grantStore.verify(raw, merchant, user, conversation, id, row.getRequestId(), "sales.read")
                        .executionId()).isEqualTo(id);
                assertThat(admin.aclLog(32)).noneMatch(entry -> appUser.equals(entry.get("username")));
                assertThat(admin.aclSetuser(appUser, new AclSetuserArgs().removeCommand(CommandType.DEL))).isEqualTo("OK");

                var result = executions.finish(identity, new FinishExecutionCommand(conversation, id, "SUCCEEDED",
                        "ACL 拒绝后仍已提交", "COMPLETE", null, null, null, "[]", "[]", null, null, null));
                assertThat(result.grantRevoked()).isFalse();
                assertThat(admin.aclLog(32)).anySatisfy(entry -> {
                    assertThat(entry.get("username")).isEqualTo(appUser);
                    assertThat(entry.get("reason")).isEqualTo("command");
                    assertThat(entry.get("context")).isEqualTo("lua");
                    assertThat(String.valueOf(entry.get("object"))).isEqualToIgnoringCase("del");
                });
                System.out.println("Redis ACL LOG verified: reason=command context=lua command=DEL user=" + appUser);
                assertThat(Objects.equals(admin.get(forward), stored) && Objects.equals(admin.get(reverse), digest)).isTrue();
                assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("SUCCEEDED");
                var message = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
                assertThat(message.content()).isEqualTo("ACL 拒绝后仍已提交");
                assertThat(message.seqNo()).isEqualTo(2L);
                expect(() -> grantStore.verify(raw, merchant, user, conversation, id, row.getRequestId(), "sales.read"),
                        ErrorCode.EXECUTION_GRANT_INVALID);
                assertThat(recovery.recoverSelected(List.of(candidate(id)))).isZero();
                assertThat(admin.exists(forward, reverse)).isEqualTo(2L);

                assertThat(admin.aclSetuser(appUser, new AclSetuserArgs().addCommand(CommandType.DEL))).isEqualTo("OK");
                // 仅测试显式撤销，不改变生产重试策略。
                grantStore.revoke(merchant, user, conversation, id);
                assertThat(admin.exists(forward, reverse)).isZero();
                assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("SUCCEEDED");
                assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT").id()).isEqualTo(message.id());

                var expired = executions.start(identity, new StartExecutionCommand(conversation, "redis-restored", "恢复验收"));
                long expiredId = expired.execution().getId();
                String expiredForward = namespace + "grant:" + ExecutionGrantService.digest(expired.grant().raw());
                String expiredReverse = namespace + "reverse:" + expiredId;
                cleanupKeys.add(expiredForward);
                cleanupKeys.add(expiredReverse);
                assertThat(admin.exists(expiredForward, expiredReverse)).isEqualTo(2L);
                var now = clock.instant();
                assertThat(jdbc.update("""
                        UPDATE agent_execution SET started_at=?,deadline_at=?
                        WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=? AND execution_source='CHAT_API'
                        """, utc(now.minusSeconds(300)), utc(now.minusSeconds(1)), expiredId, merchant, user, conversation))
                        .isEqualTo(1);
                assertThat(recovery.recoverSelected(List.of(candidate(expiredId)))).isEqualTo(1);
                var recovered = executionMapper.findOwned(merchant, user, conversation, expiredId);
                assertThat(recovered.getStatus()).isEqualTo("INTERRUPTED");
                assertThat(recovered.getErrorCode()).isEqualTo("AGENT_TIMEOUT");
                assertThat(messageMapper.findRole(merchant, conversation, expiredId, "ASSISTANT")).isNull();
                assertThat(admin.exists(expiredForward, expiredReverse)).isZero();
                login.logout(session.token());
                assertThat(admin.dbsize()).isZero();
                System.out.println("Redis wire evidence: ACL LOG recorded Lua DEL denial; explicit repeal succeeded after permission restored");
            } finally {
                try {
                    factory.destroy();
                } finally {
                    try {
                        if (!cleanupKeys.isEmpty()) admin.del(cleanupKeys.toArray(String[]::new));
                    } finally {
                        assertThat(admin.aclDeluser(appUser)).isEqualTo(1L);
                    }
                    assertThat(admin.dbsize()).isZero();
                    assertThat(admin.info("keyspace").lines().noneMatch(line -> line.matches("^db[0-9]+:.*"))).isTrue();
                }
            }
        }
    }

    private void setupDatabase() {
        verifyDatabaseTarget(dataSource, jdbc);
        assertThat(executionMapper.sourceColumnPresent()).isEqualTo(1);
        baseline = counts();
        fixtureName = "ea" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        merchant = insert("INSERT INTO merchant (merchant_code,name) VALUES (?,?)", fixtureName, "撤销故障验收");
        user = insert("INSERT INTO sys_user (merchant_id,username,password_hash,display_name) VALUES (?,?,?,?)",
                merchant, fixtureName, encoder.encode(UUID.randomUUID().toString()), "撤销故障验收");
        conversation = insert("INSERT INTO conversation (merchant_id,user_id) VALUES (?,?)", merchant, user);
    }

    @AfterEach
    void cleanupDatabase() {
        if (baseline == null || !cleanup.canClean(fixtureName)) return;
        if (!cleanup.attempt("核实专用 MySQL", () -> verifyDatabaseTarget(dataSource, jdbc))) return;
        if (conversation > 0) {
            cleanup.attempt("清理本轮消息", () -> jdbc.update("""
                    DELETE m FROM chat_message m JOIN conversation c
                    ON m.conversation_id=c.id AND m.merchant_id=c.merchant_id
                    WHERE c.id=? AND c.merchant_id=? AND c.user_id=?
                    """, conversation, merchant, user));
            cleanup.attempt("清理本轮执行", () -> jdbc.update("""
                    DELETE FROM agent_execution WHERE conversation_id=? AND merchant_id=? AND user_id=?
                    """, conversation, merchant, user));
            cleanup.attempt("清理本轮会话", () -> jdbc.update("""
                    DELETE FROM conversation WHERE id=? AND merchant_id=? AND user_id=?
                    """, conversation, merchant, user));
        }
        if (user > 0) cleanup.attempt("清理本轮用户", () -> jdbc.update(
                "DELETE FROM sys_user WHERE id=? AND merchant_id=? AND username=?", user, merchant, fixtureName));
        if (merchant > 0) cleanup.attempt("清理本轮商家", () -> jdbc.update(
                "DELETE FROM merchant WHERE id=? AND merchant_code=?", merchant, fixtureName));
        cleanup.attempt("核对十表基线", () -> assertThat(counts()).isEqualTo(baseline));
    }

    private Map<String, Long> counts() {
        var result = new TreeMap<String, Long>();
        for (String table : ExecutionFixture.TABLES) {
            result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class));
        }
        return result;
    }

    private long insert(String sql, Object... values) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
            return statement;
        }, keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    private AgentExecutionMapper.Candidate candidate(long id) {
        var row = executionMapper.findOwned(merchant, user, conversation, id);
        return new AgentExecutionMapper.Candidate(id, merchant, user, conversation, row.getDeadlineAt());
    }

    private static RedisStandaloneConfiguration target() {
        String host = required("PHASE07_REDIS_HOST");
        int port = Integer.parseInt(required("PHASE07_REDIS_PORT"));
        if (!"192.168.82.100".equals(host) || port != 6380) {
            throw new IllegalStateException("Phase 07-B requires the approved disposable Redis endpoint");
        }
        if (!required("PHASE07_REDIS_RUN_ID").matches("[0-9a-f]{40}")) {
            throw new IllegalStateException("Invalid expected Redis run_id");
        }
        var target = new RedisStandaloneConfiguration(host, port);
        target.setDatabase(15);
        target.setUsername(System.getenv().getOrDefault("PHASE07_REDIS_ADMIN_USER", "default"));
        target.setPassword(RedisPassword.of(required("PHASE07_REDIS_ADMIN_PASSWORD")));
        return target;
    }

    private static LettuceConnectionFactory connectionFactory(RedisStandaloneConfiguration target) {
        var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(5))
                .shutdownTimeout(Duration.ZERO).build();
        return new LettuceConnectionFactory(target, client);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class IsolatedRedis {
        @Bean
        LettuceConnectionFactory redisConnectionFactory() {
            return connectionFactory(target());
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing " + name + " for the isolated Redis");
        return value;
    }
}
