package com.shoppilot.demo;

import com.shoppilot.backend.BackendJavaApplication;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.ExecutionRecoveryService;
import com.shoppilot.backend.service.LoginSessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** 仅在本轮带随机标记的空库及回环 Redis DB 15 上运行。 */
class DemoAcceptanceIT {
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build();
    private final BufferedReader bridge = new BufferedReader(new java.io.InputStreamReader(System.in));
    private String incoming = UUID.randomUUID().toString(), outgoing = UUID.randomUUID().toString();
    private boolean forwarded;
    private final String password = System.getenv("LITE_PASSWORD");
    private JdbcTemplate db;
    private DemoSeed.Owner owner;
    private String origin, token, url, marker;
    private final String run = "lite02-" + UUID.randomUUID() + "-";
    private final List<Long> conversations = new java.util.ArrayList<>();
    private int redis;
    private Path storage;

    // 仅限测试制品。跨机运行时通过 SSH 私有管道控制本地 Worker，凭据不进入参数或日志。
    public static void main(String[] args) throws Exception {
        var test = new DemoAcceptanceIT();
        test.forwarded = true;
        test.incoming = test.bridge.readLine();
        test.outgoing = test.bridge.readLine();
        test.acceptance(Path.of("storage").toAbsolutePath());
        System.out.println("LITE02_PASS");
    }

    @Test void acceptance(@TempDir Path directory) throws Exception {
        storage = directory;
        int port = Integer.getInteger("demo.test.port", 0);
        redis = Integer.getInteger("demo.test.redis", 0);
        if (forwarded) assertThat(port).isEqualTo(3306);
        else assertThat(port).isBetween(49152, 65535);
        assertThat(redis).isBetween(49152, 65535).isNotEqualTo(port);
        marker = java.util.Objects.requireNonNull(System.getenv("LITE_MARKER"));
        url = "jdbc:mysql://127.0.0.1:" + port + "/shop_pilot_lite02_test?connectionTimeZone=UTC"
                + "&forceConnectionTimeZoneToSession=true";
        var source = new DriverManagerDataSource(url, "lite02_it", System.getenv("LITE_DB"));
        try (var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(source.getConnection(), true)) {
            db = new JdbcTemplate(single);
            try {
                runCases(source);
            } finally {
                // 关闭本轮应用后仅清理本轮创建的会话，历史验收数据保留。
                for (long conversation : conversations) {
                    for (long execution : db.queryForList("SELECT id FROM agent_execution WHERE conversation_id=? AND client_request_id LIKE ?",
                            Long.class, conversation, run + "%")) {
                        db.update("DELETE FROM agent_tool_receipt WHERE execution_id=?", execution);
                        db.update("DELETE FROM chat_message WHERE execution_id=?", execution);
                        db.update("DELETE FROM demo_reservation WHERE execution_id=?", execution);
                        db.update("DELETE FROM agent_execution WHERE id=?", execution);
                    }
                    db.update("DELETE FROM conversation WHERE id=? AND title LIKE ?", conversation, run + "%");
                }
            }
        }
    }

    private void runCases(DriverManagerDataSource source) throws Exception {
        assertThat(db.queryForObject("SELECT marker FROM demo_test_guard", String.class)).isEqualTo(marker);
        assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_lite02_test");
        assertThat(count("merchant WHERE merchant_code NOT IN ('SHOPPILOT_DEMO','OTHER')")).isZero();
        owner = new DemoSeed(new JdbcTemplate(source)).seed(password);
        if (count("merchant WHERE merchant_code='OTHER'") == 0)
            db.update("INSERT INTO merchant (merchant_code,name,status) VALUES ('OTHER','other','ACTIVE')");
        long other = db.queryForObject("SELECT id FROM merchant WHERE merchant_code='OTHER'", Long.class);
        for (long merchant : List.of(other, owner.merchant())) {
            String username = merchant == other ? "regular" : "extra";
            if (db.queryForObject("SELECT COUNT(*) FROM sys_user WHERE merchant_id=? AND username=?", Integer.class,
                    merchant, username) == 1) continue;
            db.update("INSERT INTO sys_user (merchant_id,username,password_hash,display_name,role,status) "
                    + "SELECT ?,?,password_hash,'other',role,status FROM sys_user WHERE id=?",
                    merchant, username, owner.user());
        }
        try (var app = start(0)) {
            cursor(app, other);
        }
        int initial = count("demo_reservation");
        try (var first = new Peer(0); var app = start(first.port)) {
            origin = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
            first.connect();
            var cache = app.getBean(StringRedisTemplate.class);
            long started = System.nanoTime();
            assertThat(cache.opsForValue().get("terminal-it-guard")).isEqualTo(marker);
            System.out.printf("A03 cold GET %d ms%n", (System.nanoTime()-started)/1000000);
            String probe = "lite02:probe:" + UUID.randomUUID();
            assertThat(cache.opsForValue().setIfAbsent(probe, marker, Duration.ofSeconds(1))).isTrue();
            assertThat(cache.getExpire(probe, TimeUnit.MILLISECONDS)).isPositive();
            await().atMost(Duration.ofSeconds(4)).until(() -> !cache.hasKey(probe));
            login("demo");
            System.out.println("A03 login OK");
            interrupt(app, first, "direct");
            for (var mode : List.of("before", "after")) {
                try (var peer = new Peer(first.port)) {
                    peer.connect();
                    interrupt(app, peer, mode);
                }
            }
            try (var peer = new Peer(first.port)) {
                peer.connect();
                normal(app, peer, "one", 1);
                normal(app, peer, "two", 2);
                normal(app, peer, "three", 0);
                expireOwnSession(app, cache);
                login("regular");
                normal(app, peer, "regular", 3);
                expireOwnSession(app, cache);
            }
        }
        assertThat(count("demo_reservation")).isEqualTo(initial + 6);
        assertThat(db.queryForObject("""
                SELECT COUNT(*) FROM demo_reservation r JOIN agent_execution e ON e.id=r.execution_id
                WHERE e.client_request_id LIKE ? AND r.chat_calls=4 AND r.tool_calls=2 AND r.cost_fen=45
                """, Integer.class, run + "%")).isEqualTo(6);
        System.out.println("A05 retained=6 chat=24 tool=12 fen=270");
        assertThat(count("agent_execution WHERE status='RUNNING' AND client_request_id NOT LIKE 'fixture%'")).isZero();
    }

    private ConfigurableApplicationContext start(int peer) {
        var app = new SpringApplication(BackendJavaApplication.class);
        app.setApplicationContextFactory(new CoordinatedApplicationContextFactory());
        app.setDefaultProperties(Map.of("lite.in", incoming, "lite.out", outgoing));
        String jdbc = peer == 0 ? url + "&sessionVariables=innodb_lock_wait_timeout=1" : url;
        return app.run("--server.address=127.0.0.1", "--server.port=" + (forwarded && peer != 0 ? 25822 : 0), "--spring.datasource.url=" + jdbc,
                "--spring.datasource.username=lite02_it", "--spring.datasource.password=${LITE_DB}", "--spring.data.redis.password=${LITE_REDIS}", "--spring.data.redis.host=127.0.0.1",
                "--spring.data.redis.port=" + redis, "--spring.data.redis.database=15", "--knowledge.storage.root=" + storage,
                "--execution.agent.base-url=http://127.0.0.1:" + (peer == 0 ? 59999 : peer),
                "--execution.service.incoming-key=${lite.in}", "--execution.service.outgoing-key=${lite.out}",
                "--execution.agent.worker-mode=real", "--execution.agent.semantic-mode=llm", "--execution.agent.catalog-tools.enabled=true",
                "--execution.agent.runtime.enabled=" + (peer != 0), "--execution.recovery.enabled=false",
                "--demo.merchant-id=" + owner.merchant(), "--demo.user-id=" + owner.user(),
                "--demo.chat-fen=10", "--demo.retrieval-fen=5");
    }

    private void expireOwnSession(ConfigurableApplicationContext app, StringRedisTemplate cache) throws Exception {
        String key = app.getBean(LoginSessionService.class).readIdentity(token).key();
        assertThat(cache.getExpire(key)).isBetween(1L, 7200L);
        assertThat(cache.expire(key, Duration.ofSeconds(1))).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> !cache.hasKey(key));
        var me = HttpRequest.newBuilder(URI.create(origin + "/api/v1/users/me")).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token).build();
        assertThat(http.send(me, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        System.out.println("A03 expired session rejected 401");
    }

    private long executionId(String mode) {
        return db.queryForObject("SELECT id FROM agent_execution WHERE client_request_id=?", Long.class, run + mode);
    }

    private int count(String from) {
        return db.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class);
    }

    private long fixture(long merchant, long user, Instant deadline, boolean reserve) {
        db.update("INSERT INTO conversation (merchant_id,user_id,title,next_message_seq) VALUES (?,?,?,1)", merchant,user,run+"fixture");
        long conversation = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        conversations.add(conversation);
        db.update("INSERT INTO agent_execution (merchant_id,user_id,conversation_id,client_request_id,request_id,status,"
                + "started_at,deadline_at,execution_source) VALUES (?,?,?,?,?,'RUNNING',?,?,'CHAT_API')",
                merchant, user, conversation, run + "fixture", UUID.randomUUID().toString(),
                deadline.minusSeconds(45), deadline);
        long execution = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (reserve) db.update("INSERT INTO demo_reservation VALUES (?,?,?,'2025-01-01',4,2,45)", execution, merchant, user);
        return execution;
    }

    private void cursor(ConfigurableApplicationContext app, long other) throws Exception {
        int prior = count("demo_reservation");
        var cache = app.getBean(StringRedisTemplate.class);
        assertThat(cache.opsForValue().get("terminal-it-guard")).isEqualTo(marker);
        var mapper = app.getBean(AgentExecutionMapper.class);
        var recovery = app.getBean(ExecutionRecoveryService.class);
        long m = owner.merchant(), u = owner.user();
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var past = now.minusSeconds(15);
        long a = fixture(m, u, past, true), b = fixture(m, u, past, true);
        fixture(other, db.queryForObject("SELECT id FROM sys_user WHERE username='regular'", Long.class), past, true);
        fixture(m, db.queryForObject("SELECT id FROM sys_user WHERE username='extra'", Long.class), past, true);
        fixture(m, u, past, false);
        fixture(m, u, now.plusSeconds(300), true);
        var batch = mapper.expiredDemo(m, u, 100, now, null);
        assertThat(batch).extracting(AgentExecutionMapper.Candidate::id).containsExactly(a,b);
        assertThat(mapper.expiredDemo(m,u,100,now,batch.get(0))).containsExactly(batch.get(1));
        assertThat(mapper.expiredDemo(m,u,100,now,batch.get(1))).isEmpty();
        db.update("UPDATE agent_execution SET deadline_at=? WHERE id=?", past.plusSeconds(1), b);
        assertThat(mapper.expiredDemo(m,u,100,now,batch.get(0))).extracting(AgentExecutionMapper.Candidate::id).containsExactly(b);
        try (var c = new DriverManagerDataSource(url, "lite02_it", System.getenv("LITE_DB")).getConnection(); var lock = c.prepareStatement("SELECT id FROM conversation WHERE id=? FOR UPDATE")) {
            c.setAutoCommit(false);
            lock.setLong(1, batch.get(0).conversationId());
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThatThrownBy(recovery::recoverExpired).isInstanceOfSatisfying(RuntimeException.class,
                        e -> assertThat(e.getClass().getSimpleName()).isEqualTo("QualificationUncertainException"));
                assertThat(recovery.recoverExpired()).isOne();
                assertThat(count("agent_execution WHERE id=" + b + " AND status='INTERRUPTED'")).isOne();
                // 此时只剩首条，下一轮从空尾段回绕后必须重新核验。
                assertThatThrownBy(recovery::recoverExpired).isInstanceOfSatisfying(RuntimeException.class,
                        e -> assertThat(e.getClass().getSimpleName()).isEqualTo("QualificationUncertainException"));
            } finally { c.rollback(); }
        }
        assertThat(recovery.recoverExpired()).isOne();
        assertThat(recovery.recoverExpired()).isZero();
        assertThat(count("demo_reservation")).isEqualTo(prior + 5);
        assertThat(mapper.expiredDemo(m,u,100,now,null)).isEmpty();
        assertThat(count("agent_execution WHERE id IN (" + a + "," + b + ") AND status='INTERRUPTED'")).isEqualTo(2);
        // 只清理本轮游标夹具，避免负例占用下一组的并发额度。
        db.update("DELETE r FROM demo_reservation r JOIN agent_execution e ON e.id=r.execution_id WHERE e.client_request_id=?", run + "fixture");
        db.update("DELETE FROM agent_execution WHERE client_request_id=?", run + "fixture");
        assertThat(count("demo_reservation")).isEqualTo(prior);
        System.out.println("A01 PASS MySQL tied/unequal deadlines, exclusions, lock timeout, second then first, retained=90");
    }
    private final class Peer implements AutoCloseable {
        private final Process process;
        private final BufferedReader out;
        private final PrintWriter in;
        private final int port;
        private long pid;

        Peer(int requested) throws Exception {
            if (forwarded) {
                process = null;
                out = bridge;
                in = new PrintWriter(System.out, true);
                port = 55921;
                in.println("PEER start");
                pid = Long.parseLong(line());
                return;
            }
            var root = Path.of("../agent-python").toRealPath();
            var builder = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(),
                    "-B", "tests/lite02_peer.py").directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
            var env = builder.environment();
            env.keySet().retainAll(List.of("SystemRoot", "SYSTEMROOT", "PATH", "Path", "TEMP", "TMP", "USERPROFILE"));
            env.put("PYTHONPATH", root.toString());
            env.put("PYTHONUTF8", "1");
            env.put("PYTHON_TO_JAVA_SERVICE_KEY", incoming);
            env.put("JAVA_TO_PYTHON_SERVICE_KEY", outgoing);
            env.put("PEER_PORT", String.valueOf(requested));
            process = builder.start();
            pid = process.pid();
            out = process.inputReader();
            in = new PrintWriter(process.getOutputStream(), true);
            try {
                port = Integer.parseInt(line());
            } catch (Exception | AssertionError e) {
                close();
                throw e;
            }
        }

        String line() throws Exception {
            await().pollInterval(Duration.ofMillis(15)).atMost(Duration.ofSeconds(12))
                    .until(() -> out.ready() || (process != null && !process.isAlive()));
            return java.util.Objects.requireNonNull(out.readLine(), "Worker 已退出");
        }

        void connect() throws Exception {
            in.println(forwarded ? "PEER connect" : origin);
            assertThat(line()).isEqualTo("ready");
        }

        tools.jackson.databind.JsonNode command(String name) throws Exception {
            in.println(forwarded ? "PEER " + name : name);
            return json.readTree(line());
        }

        @Override public void close() throws Exception {
            if (forwarded) {
                if (pid > 0) {
                    in.println("PEER kill");
                    assertThat(Long.parseLong(line())).isEqualTo(pid);
                    pid = -pid;
                }
                return;
            }
            if (process.isAlive()) process.destroyForcibly();
            assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
            in.close();
            out.close();
        }
    }
    private HttpRequest request(String path, Map<String, ?> body) {
        var b = HttpRequest.newBuilder(URI.create(origin + "/api/v1/" + path))
                .timeout(Duration.ofSeconds(55)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (path.equals("chat/stream")) b.header("Accept", "text/event-stream");
        return b.build();
    }

    private String post(String path, Map<String, ?> body, int status, String field) throws Exception {
        var response = http.send(request(path,body), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(status);
        return json.readTree(response.body()).path("data").path(field).asString();
    }

    private void login(String user) throws Exception {
        token = null;
        token = post("auth/login", Map.of("username", user, "password", password), 200, "access_token");
    }

    private HttpRequest chat(Peer peer, String mode) throws Exception {
        assertThat(peer.command(mode).asBoolean()).isTrue();
        String conversation = post("conversations", Map.of("title", run + mode), 201, "id");
        conversations.add(Long.valueOf(conversation));
        return request("chat/stream", Map.of("conversation_id", conversation, "client_request_id", run + mode,
                "content", "我的店铺现在有什么商品？"));
    }

    private void normal(ConfigurableApplicationContext app, Peer peer, String mode, int calls) throws Exception {
        var result = http.send(chat(peer, mode), HttpResponse.BodyHandlers.ofString());
        var audit = peer.command("audit");
        long id = executionId(mode);
        var status = db.queryForObject("SELECT status FROM agent_execution WHERE id=?", String.class, id);
        System.out.printf("A04 %s http=%d %s state=%s receipts=%d%n",mode,result.statusCode(),audit,status,
                count("agent_tool_receipt WHERE execution_id=" + id));
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(audit.path("context").asInt()).isOne();
        assertThat(audit.path("proposed").asInt()).isEqualTo(calls == 0 ? 3 : calls);
        assertThat(audit.path("tools").asInt()).isEqualTo(calls);
        assertThat(status).isEqualTo(calls == 0 ? "FAILED" : "SUCCEEDED");
        assertThat(result.body().contains(status)).isTrue();
        assertThat(count("agent_tool_receipt WHERE execution_id=" + id)).isEqualTo(calls);
        assertThat(count("agent_tool_receipt WHERE tool_status='SUCCEEDED' AND tool_result IS NOT NULL AND execution_id=" + id)).isEqualTo(calls);
        assertThat(count("demo_reservation WHERE execution_id=" + id)).isEqualTo(mode.equals("regular") ? 0 : 1);
        released(app);
    }

    private void released(ConfigurableApplicationContext app) {
        var runtime = app.getBean(AgentExecutionRuntime.class);
        await().atMost(Duration.ofSeconds(10)).until(() -> runtime.counts().registered() == 0);
    }

    private void interrupt(ConfigurableApplicationContext app, Peer peer, String mode) throws Exception {
        var response = http.sendAsync(chat(peer, mode), HttpResponse.BodyHandlers.ofInputStream());
        boolean before = mode.equals("before");
        await().atMost(Duration.ofSeconds(15)).until(() -> peer.command("audit").path(before ? "context" : "provider").asInt() > 0);
        if (before) assertThat(response.isDone()).isFalse();
        else {
            var stream = response.get(5, TimeUnit.SECONDS);
            assertThat(stream.statusCode()).isEqualTo(200);
            assertThat(stream.body().read()).isNotNegative();
        }
        long id = executionId(mode);
        var cache = app.getBean(StringRedisTemplate.class);
        var index = "shop-pilot:auth:grant-execution:" + id;
        var key = "shop-pilot:auth:grant:" + cache.opsForValue().get(index);
        assertThat(cache.getExpire(index)).isBetween(1L,210L);
        assertThat(cache.getExpire(key)).isBetween(1L,210L);
        var requestId = db.queryForObject("SELECT request_id FROM agent_execution WHERE id=?",String.class,id);
        var conversation = db.queryForObject("SELECT conversation_id FROM agent_execution WHERE id=?",Long.class,id);
        String grant = peer.command("grant").asString();
        if (mode.equals("direct")) direct(id, grant, requestId);
        assertThat(peer.command("audit").path("context").asInt()).isOne();
        assertThat(count("agent_execution e JOIN demo_reservation r ON e.id=r.execution_id WHERE e.status='RUNNING' AND e.id=" + id)).isOne();
        peer.close();
        var stream = response.get(12,TimeUnit.SECONDS);
        try (var input = stream.body()) {
            input.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (java.io.IOException disconnected) {
            assertThat(before).isFalse();
        }
        await().pollInterval(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(60)).until(() -> count("agent_execution WHERE status<>'RUNNING' AND id=" + id) == 1);
        released(app);
        assertThat(cache.hasKey(index)).isFalse();
        assertThat(cache.hasKey(key)).isFalse();
        assertThat(http.send(tool(grant,requestId,"late",1), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
        assertThat(count("agent_execution WHERE status='INTERRUPTED' AND finished_at IS NOT NULL AND id=" + id)).isOne();
        assertThatThrownBy(() -> app.getBean(ExecutionGrantService.class).verifyContext(grant,id,conversation,requestId))
                .isInstanceOf(BusinessException.class);
        assertThat(count("chat_message WHERE role='ASSISTANT' AND execution_id=" + id)).isZero();
        assertThat(count("demo_reservation WHERE cost_fen=45 AND execution_id=" + id)).isOne();
        assertThat(count("agent_tool_receipt WHERE execution_id=" + id)).isEqualTo(mode.equals("direct") ? 2 : 0);
        System.out.printf("A02 %s pid=%d http=%d state=%s retired revoked%n",mode,Math.abs(peer.pid),stream.statusCode(),
                db.queryForObject("SELECT status FROM agent_execution WHERE id=?",String.class,id));
    }

    private HttpRequest tool(String grant, String requestId, String call, int page) {
        return HttpRequest.newBuilder(URI.create(origin + "/internal/v1/tools/products/list"))
                .timeout(Duration.ofSeconds(30)).header("X-Service-Key", incoming).header("X-Execution-Grant", grant)
                .header("X-Request-ID", requestId).header("Content-Type","application/json").header("Accept","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("tool_call_id",call,"page",page,"size",10)))).build();
    }

    private void direct(long id, String grant, String requestId) throws Exception {
        var handler = HttpResponse.BodyHandlers.ofString();
        var first = tool(grant,requestId,"first",1);
        assertThat(http.send(first,handler).statusCode()).isEqualTo(200);
        assertThat(http.send(first,handler).statusCode()).isEqualTo(200);
        assertThat(http.send(tool(grant,requestId,"first",2),handler).statusCode()).isEqualTo(400);
        var left = http.sendAsync(tool(grant,requestId,"left",1),handler);
        var right = http.sendAsync(tool(grant,requestId,"right",1),handler);
        var codes = List.of(left.get().statusCode(),right.get().statusCode());
        int total = count("agent_tool_receipt WHERE execution_id=" + id);
        System.out.printf("A04 direct replay=200 conflict=400 parallel=%s receipts=%d%n",codes,total);
        assertThat(codes).containsExactlyInAnyOrder(200,400);
        assertThat(total).isEqualTo(2);
        assertThat(http.send(first,handler).statusCode()).isEqualTo(200);
        assertThat(http.send(tool(grant,requestId,"third",1),handler).statusCode()).isEqualTo(400);
    }
}
