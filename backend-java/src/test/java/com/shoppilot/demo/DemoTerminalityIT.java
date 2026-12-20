package com.shoppilot.demo;

import com.shoppilot.backend.BackendJavaApplication;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.ExecutionRecoveryService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.service.LoginSessionService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** 仅在一次性回环 MySQL 和 Redis DB 15 上显式执行。 */
class DemoTerminalityIT {
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build();
    private String api, token;
    private JdbcTemplate db;

    @Test void preHeaderFailuresReleaseSlotsAndKeepReservations(@TempDir Path storage) throws Exception {
        int port = Integer.getInteger("demo.test.port", 0);
        int redis = Integer.getInteger("demo.test.redis", 0);
        assertThat(port).isBetween(49152, 65535);
        assertThat(redis).isBetween(49152, 65535).isNotEqualTo(port);
        var marker = UUID.fromString(System.getProperty("demo.test.marker")).toString();
        String url = "jdbc:mysql://127.0.0.1:" + port
                + "/shop_pilot_auth_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        db = new JdbcTemplate(new DriverManagerDataSource(url, "root", ""));
        assertThat(db.queryForObject("SELECT marker FROM demo_test_guard", String.class)).isEqualTo(marker);
        assertThat(count("merchant")).isZero();
        String password = UUID.randomUUID().toString();
        var owner = new DemoSeed(db).seed(password);
        var peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var posts = new AtomicInteger();
        var grant = new AtomicReference<String>();
        var release = new CountDownLatch(1);
        peer.createContext("/internal/v1/agent/stream", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                // 第一次直接退出，第二次保持连接但不发响应头。
                if (posts.incrementAndGet() == 2) {
                    grant.set(exchange.getRequestHeaders().getFirst("X-Execution-Grant"));
                    release.await(30, TimeUnit.SECONDS);
                }
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        peer.start();
        String[] args = {"--server.address=127.0.0.1", "--server.port=0", "--spring.datasource.url=" + url,
                "--spring.datasource.username=root", "--spring.datasource.password=", "--spring.data.redis.host=127.0.0.1",
                "--spring.data.redis.port=" + redis, "--spring.data.redis.database=15", "--knowledge.storage.root=" + storage,
                "--execution.agent.base-url=http://127.0.0.1:" + peer.getAddress().getPort(),
                "--execution.agent.worker-mode=mock",
                "--execution.recovery.enabled=false", "--demo.merchant-id=" + owner.merchant(), "--demo.user-id=" + owner.user(),
                "--demo.seconds=18", "--demo.concurrency=2", "--demo.chat-fen=10", "--demo.retrieval-fen=5"};
        try (var app = start(args, true)) {
            var cache = app.getBean(StringRedisTemplate.class);
            assertThat(cache.opsForValue().get("terminal-it-guard")).isEqualTo(marker);
            api = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port") + "/api/v1/";
            var login = post("auth/login", Map.of("username", "demo", "password", password));
            assertThat(login.statusCode()).isEqualTo(200);
            token = json.readTree(login.body()).path("data").path("access_token").asString();
            String first = conversation(), second = conversation(), third = conversation();
            assertThat(chat(first, "exit")).isEqualTo(502);
            assertThat(chat(second, "timeout")).isEqualTo(504);
            release.countDown();
            assertThat(posts).hasValue(2);
            assertThat(app.getBean(ExecutionRecoveryService.class).recoverExpired()).isZero();
            assertThat(count("agent_execution WHERE status='RUNNING'")).isEqualTo(2);
            assertThat(chat(third, "blocked")).isEqualTo(429);
            assertThat(count("demo_reservation")).isEqualTo(2);
            await().atMost(Duration.ofSeconds(25)).until(() -> interrupted() == 2);
            assertThat(posts).hasValue(2);
            assertLateFinishFenced(app, Long.valueOf(second), grant.get());
            peer.stop(0);
            // 同会话再次准入，已关闭的回环端口明确拒绝连接。
            assertThat(chat(first, "refused")).isEqualTo(503);
            assertThat(chat(third, "race")).isEqualTo(503);
            assertThat(count("demo_reservation")).isEqualTo(4);
        } finally {
            release.countDown();
            peer.stop(0);
        }
        // Java 上下文关闭期间跨过截止点，重建后由启动扫描恢复。
        await().atMost(Duration.ofSeconds(25)).until(() ->
                count("agent_execution WHERE client_request_id IN ('refused','race') AND deadline_at <= UTC_TIMESTAMP(3)") == 2);
        // 对同一个过期候选并发执行两个独立恢复轮次，另一个留给正式启动扫描。
        try (var maintenance = start(args, false)) {
            var mapper = maintenance.getBean(AgentExecutionMapper.class);
            var pending = mapper.expiredDemo(owner.merchant(), owner.user(), 100, maintenance.getBean(Clock.class).instant(), null);
            assertThat(pending).hasSize(2);
            race(maintenance, pending.get(0));
            assertThat(interrupted()).isEqualTo(3);
        }
        try (var restarted = start(args, true)) {
            assertThat(interrupted()).isEqualTo(4);
            assertThat(restarted.getBean(ExecutionRecoveryService.class).recoverExpired()).isZero();
            assertThat(count("demo_reservation WHERE chat_calls=4 AND tool_calls=2 AND cost_fen=45")).isEqualTo(4);
            assertThat(count("chat_message m JOIN demo_reservation r ON m.execution_id=r.execution_id")).isEqualTo(4);
            assertThat(count("agent_tool_receipt t JOIN demo_reservation r ON t.execution_id=r.execution_id")).isZero();
            var cache = restarted.getBean(StringRedisTemplate.class);
            for (long id : db.queryForList("SELECT execution_id FROM demo_reservation", Long.class)) {
                assertThat(cache.hasKey("shop-pilot:auth:grant-execution:" + id)).isFalse();
            }
        }
    }

    private void race(ConfigurableApplicationContext app, AgentExecutionMapper.Candidate candidate) throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Integer> recover = () -> {
                var service = new ExecutionRecoveryService(app.getBean(AgentExecutionMapper.class),
                        app.getBean(AgentExecutionService.class), app.getBean(Clock.class), false);
                barrier.await(5, TimeUnit.SECONDS);
                return service.recoverSelected(List.of(candidate));
            };
            var first = pool.submit(recover);
            var second = pool.submit(recover);
            assertThat(first.get(15, TimeUnit.SECONDS) + second.get(15, TimeUnit.SECONDS)).isOne();
        } finally { pool.shutdownNow(); }
    }

    private void assertLateFinishFenced(ConfigurableApplicationContext app, Long conversation, String grant) {
        var id = db.queryForObject("SELECT id FROM agent_execution WHERE client_request_id='timeout'", Long.class);
        var request = db.queryForObject("SELECT request_id FROM agent_execution WHERE id=?", String.class, id);
        assertThat(grant != null).isTrue();
        assertThatThrownBy(() -> app.getBean(ExecutionGrantService.class).verifyContext(grant, id, conversation, request))
                .isInstanceOf(BusinessException.class);
        var identity = ExecutionIdentity.from(app.getBean(LoginAuthenticationService.class).authenticate(token),
                app.getBean(LoginSessionService.class).readIdentity(token));
        var late = new FinishExecutionCommand(conversation, id, "SUCCEEDED", "迟到答复", "COMPLETE",
                null, null, null, "[]", "[]", null, null, null);
        assertThat(app.getBean(AgentExecutionService.class).finish(identity, late).execution().getStatus())
                .isEqualTo("INTERRUPTED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT'",
                Integer.class, id)).isZero();
    }

    private ConfigurableApplicationContext start(String[] args, boolean runtime) {
        var app = new SpringApplication(BackendJavaApplication.class);
        app.setApplicationContextFactory(new CoordinatedApplicationContextFactory());
        args = java.util.Arrays.copyOf(args, args.length + 1);
        args[args.length - 1] = "--execution.agent.runtime.enabled=" + runtime;
        return app.run(args);
    }

    private int interrupted() {
        return count("agent_execution e JOIN demo_reservation r ON e.id=r.execution_id "
                + "WHERE e.status='INTERRUPTED' AND e.error_code='AGENT_TIMEOUT' AND e.finished_at>=e.deadline_at");
    }

    private int count(String from) {
        return db.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class);
    }

    private String conversation() throws Exception {
        var result = post("conversations", Map.of("title", "终态回归"));
        assertThat(result.statusCode()).isEqualTo(201);
        return json.readTree(result.body()).path("data").path("id").asString();
    }

    private int chat(String conversation, String key) throws Exception {
        return post("chat/stream", Map.of("conversation_id", conversation, "client_request_id", key,
                "content", "终态回归")).statusCode();
    }

    private HttpResponse<String> post(String path, Map<String, String> payload) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(api + path)).timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (path.equals("chat/stream")) request.header("Accept", "text/event-stream");
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
