package com.shoppilot.demo;

import com.shoppilot.backend.BackendJavaApplication;
import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.sun.net.httpserver.HttpServer;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 独占空库和回环 Redis DB 15。只终止本测试直接创建的 Java 子进程。 */
class DemoProcessTerminalityIT {
    private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .version(HttpClient.Version.HTTP_1_1).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private JdbcTemplate db;
    private String api, token, conversation;

    @Test void cancelBeforeAndAfterHeadersThenRecoverAcrossJvmCrash(@TempDir Path dir) throws Exception {
        int mysql = Integer.getInteger("demo.test.port", 0);
        int redis = Integer.getInteger("demo.test.redis", 0);
        assertThat(mysql).isBetween(49152, 65535);
        assertThat(redis).isBetween(49152, 65535).isNotEqualTo(mysql);
        String marker = UUID.fromString(System.getProperty("demo.test.marker")).toString();
        String url = "jdbc:mysql://127.0.0.1:" + mysql
                + "/shop_pilot_auth_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        db = new JdbcTemplate(new DriverManagerDataSource(url, "root", ""));
        assertThat(db.queryForObject("SELECT marker FROM demo_test_guard", String.class)).isEqualTo(marker);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM merchant", Integer.class)).isZero();
        var cache = RedisClient.create(RedisURI.Builder.redis("127.0.0.1", redis).withDatabase(15).build());
        try (var connection = cache.connect()) {
            assertThat(connection.sync().get("terminal-it-guard")).isEqualTo(marker);
        } finally { cache.shutdown(); }

        String password = UUID.randomUUID().toString();
        var owner = new DemoSeed(db).seed(password);
        var entered = new CountDownLatch[]{new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1)};
        var release = new CountDownLatch[]{new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1)};
        var posts = new AtomicInteger();
        var worker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        worker.createContext("/internal/v1/agent/stream", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                int i = posts.getAndIncrement();
                if (i >= entered.length) return;
                if (i == 1) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                    exchange.getResponseHeaders().set("X-Request-ID", exchange.getRequestHeaders().getFirst("X-Request-ID"));
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().flush();
                }
                entered[i].countDown();
                release[i].await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        worker.start();
        var launch = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-Djdk.httpclient.disableRetryConnect=true", "-Djdk.httpclient.enableAllMethodRetry=false",
                "-cp", System.getProperty("java.class.path"), Server.class.getName(),
                "--spring.profiles.active=unit", "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=" + url, "--spring.datasource.username=root", "--spring.datasource.password=",
                "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=" + redis,
                "--spring.data.redis.database=15", "--spring.data.redis.password=", "--knowledge.storage.root=" + dir,
                "--execution.agent.base-url=http://127.0.0.1:" + worker.getAddress().getPort(),
                "--execution.agent.runtime.enabled=true", "--execution.agent.worker-mode=mock",
                "--execution.recovery.enabled=false", "--demo.merchant-id=" + owner.merchant(),
                "--demo.user-id=" + owner.user(), "--demo.seconds=8", "--demo.concurrency=1",
                "--demo.chat-fen=10", "--demo.retrieval-fen=5", "--logging.file.name=" + dir.resolve("server.log"))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process child = null;
        try {
            child = start(launch, dir.resolve("first"));
            long initialPid = child.pid();
            token = post("auth/login", Map.of("username", "demo", "password", password), 200, "access_token");
            conversation = post("conversations", Map.of("title", "跨进程恢复"), 201, "id");

            var before = http.sendAsync(chat("before"), HttpResponse.BodyHandlers.ofString());
            assertThat(entered[0].await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(before.cancel(true)).isTrue();
            stillRunning("before");
            release[0].countDown();
            await().atMost(Duration.ofSeconds(20)).until(() -> expiredAndRecovered("before"));
            awaitRetirement(child, dir, 1);

            var after = http.sendAsync(chat("after"), HttpResponse.BodyHandlers.ofInputStream());
            assertThat(entered[1].await(10, TimeUnit.SECONDS)).isTrue();
            var response = after.get(10, TimeUnit.SECONDS);
            try (var stream = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("content-type").orElseThrow()).startsWith("text/event-stream");
                await().atMost(Duration.ofSeconds(4)).until(() -> stream.available() > 0);
                assertThat(stream.read()).isEqualTo((int) 'e');
            }
            stillRunning("after");
            release[1].countDown();
            await().atMost(Duration.ofSeconds(20)).until(() -> status("after").equals("INTERRUPTED"));
            awaitRetirement(child, dir, 2);

            var pending = http.sendAsync(chat("crash"), HttpResponse.BodyHandlers.ofString());
            assertThat(entered[2].await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(status("crash")).isEqualTo("RUNNING");
            var reserved = reservations();
            assertThat(reserved).isEqualTo("3:12:6:135");
            kill(child);
            release[2].countDown();
            await().atMost(Duration.ofSeconds(10)).until(pending::isDone);
            await().atMost(Duration.ofSeconds(15)).until(() -> db.queryForObject("""
                    SELECT COUNT(*) FROM agent_execution WHERE client_request_id='crash'
                    AND status='RUNNING' AND deadline_at <= UTC_TIMESTAMP(3)
                    """, Integer.class) == 1);
            assertThat(reservations()).isEqualTo(reserved);
            child = start(launch, dir.resolve("second"));
            assertThat(child.pid()).isNotEqualTo(initialPid);
            assertThat(expiredAndRecovered("crash")).isTrue();
            assertThat(reservations()).isEqualTo(reserved);
            // 复用原会话和登录态，确认并发名额可用且没有重新派发旧请求。
            assertThat(http.send(chat("next"), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(502);
            assertThat(posts).hasValue(4);
            await().atMost(Duration.ofSeconds(20)).until(() -> expiredAndRecovered("next"));
            assertThat(reservations()).isEqualTo("4:16:8:180");
            var log = Files.readString(dir.resolve("server.log"));
            assertThat(log.contains("Started ")).isTrue();
            assertThat(log.contains("AsyncContextImpl.complete(")).isFalse();
            System.out.printf("Demo JVM %d -> %d, before=%s after=%s crash=%s next=%s, reservations=%s%n",
                    initialPid, child.pid(), status("before"), status("after"), status("crash"), status("next"), reservations());
        } finally {
            for (var latch : release) latch.countDown();
            worker.stop(0);
            if (child != null && child.isAlive()) kill(child);
        }
    }

    private Process start(ProcessBuilder launch, Path ready) throws Exception {
        launch.environment().put("DEMO_TEST_READY", ready.toString());
        var child = launch.start();
        try {
            await().atMost(Duration.ofSeconds(60)).failFast(() -> !child.isAlive())
                    .until(() -> Files.exists(ready) && Files.size(ready) > 0);
            api = "http://127.0.0.1:" + Integer.parseInt(Files.readString(ready)) + "/api/v1/";
            return child;
        } catch (Exception | AssertionError failure) {
            kill(child);
            throw failure;
        }
    }

    // 数据库提交可能早于容器 onComplete 和登记释放，不靠重试业务请求探测。
    private void awaitRetirement(Process child, Path dir, int round) throws Exception {
        child.getOutputStream().write(round);
        child.getOutputStream().flush();
        await().atMost(Duration.ofSeconds(12)).failFast(() -> !child.isAlive())
                .until(() -> Files.exists(dir.resolve("retired-" + round)));
    }

    private static void kill(Process child) throws InterruptedException {
        child.destroyForcibly();
        assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
    }

    private void stillRunning(String key) {
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(3)).until(() -> status(key).equals("RUNNING"));
    }

    private String status(String key) {
        return db.queryForObject("SELECT status FROM agent_execution WHERE client_request_id=?", String.class, key);
    }

    private boolean expiredAndRecovered(String key) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM agent_execution WHERE client_request_id=? AND status='INTERRUPTED'
                AND error_code='AGENT_TIMEOUT' AND finished_at >= deadline_at
                """, Integer.class, key) == 1;
    }

    private String reservations() {
        return db.queryForObject("SELECT CONCAT_WS(':',COUNT(*),SUM(chat_calls),SUM(tool_calls),SUM(cost_fen)) FROM demo_reservation",
                String.class);
    }

    private HttpRequest chat(String key) {
        return request("chat/stream", Map.of("conversation_id", conversation, "client_request_id", key, "content", "终态测试"))
                .header("Accept", "text/event-stream").build();
    }

    private String post(String path, Map<String, String> data, int expected, String field) throws Exception {
        var response = http.send(request(path, data).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(expected);
        return json.readTree(response.body()).path("data").path(field).asString();
    }

    private HttpRequest.Builder request(String path, Map<String, String> data) {
        var request = HttpRequest.newBuilder(URI.create(api + path)).timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(data)));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return request;
    }

    public static final class Server {
        public static void main(String[] args) throws Exception {
            var app = new SpringApplication(BackendJavaApplication.class);
            app.setApplicationContextFactory(new CoordinatedApplicationContextFactory());
            app.addInitializers(CoordinatedApplicationContextFactory::registerShutdownCompletion);
            var context = app.run(args);
            var ready = Path.of(System.getenv("DEMO_TEST_READY"));
            Files.writeString(ready, context.getEnvironment().getRequiredProperty("local.server.port"));
            var runtime = context.getBean(AgentExecutionRuntime.class);
            for (int round; (round = System.in.read()) != -1;) {
                await().atMost(Duration.ofSeconds(10)).until(() -> runtime.counts().registered() == 0);
                Files.createFile(ready.resolveSibling("retired-" + round));
            }
        }
    }
}
