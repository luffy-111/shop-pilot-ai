package com.shoppilot.demo;

import com.shoppilot.backend.BackendJavaApplication;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentModelDispatchMapper;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.LoginSessionService;
import com.shoppilot.backend.service.ModelDispatchGuardService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 12 Lite-04C-01 真实隔离 MySQL/Redis + 双独立 Python Worker 进程并发验收。
 * 仅连接专库 shop_pilot_lite02_test（UTC）与独立 Redis DB 15，不随默认 unit 离线测试运行。
 */
class CrossWorkerModelDispatchIT {
    private final JsonMapper json = JsonMapper.builder().build();
    private final String runPrefix = "lite04c01-" + UUID.randomUUID().toString().substring(0, 8) + "-";
    private final List<Long> createdConversations = new ArrayList<>();
    private final List<Long> createdExecutions = new ArrayList<>();

    @ParameterizedTest
    @ValueSource(strings = {"original", "drop", "chatFirst", "embeddingFirst", "chatRepeat", "embeddingRepeat",
            "lateChat", "lateEmbedding", "legacyInFlight", "legacyUnknown", "sequential", "rollback"})
    void verifyCrossWorkerModelDispatchGuardOnRealMysqlAndRedis(String scenario) throws Exception {
        int mysqlPort = Integer.getInteger("demo.test.port", 55823);
        int redisPort = Integer.getInteger("demo.test.redis", 55824);
        String dbPassword = requireEnv("LITE_DB");
        String redisPassword = requireEnv("LITE_REDIS");
        String marker = requireEnv("LITE_MARKER");

        String jdbcUrl = "jdbc:mysql://127.0.0.1:" + mysqlPort
                + "/shop_pilot_lite02_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        var ds = new DriverManagerDataSource(jdbcUrl, "lite02_it", dbPassword);
        try (var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(ds.getConnection(), true)) {
            var db = new JdbcTemplate(single);
            runVerification(db, jdbcUrl, dbPassword, redisPort, redisPassword, marker, scenario);
        }
    }

    private void runVerification(
            JdbcTemplate db, String jdbcUrl, String dbPassword, int redisPort, String redisPassword, String marker, String scenario
    ) throws Exception {

        // 1. 强隔离前置核验：确认目标为专用测试库而非生产库。
        assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_lite02_test");
        assertThat(db.queryForObject("SELECT marker FROM demo_test_guard", String.class)).isEqualTo(marker);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE status='RUNNING'", Integer.class)).isZero();
        int initialReservations = db.queryForObject("SELECT COUNT(*) FROM demo_reservation", Integer.class);

        long merchantId = db.queryForObject("SELECT id FROM merchant WHERE merchant_code='SHOPPILOT_DEMO'", Long.class);
        long userId = db.queryForObject(
                "SELECT id FROM sys_user WHERE merchant_id=? AND username='demo'", Long.class, merchantId);

        String incomingKey = "lite04c01-in-" + UUID.randomUUID();
        String outgoingKey = "lite04c01-out-" + UUID.randomUUID();

        ConfigurableApplicationContext app = null;
        String sessionKey = null;
        try {
            app = startApp(jdbcUrl, dbPassword, redisPort, redisPassword, merchantId, userId, incomingKey, outgoingKey);
            var redis = app.getBean(StringRedisTemplate.class);
            assertThat(redis.opsForValue().get("terminal-it-guard")).isEqualTo(marker);

            int serverPort = Integer.parseInt(app.getEnvironment().getRequiredProperty("local.server.port"));
            String baseUrl = "http://127.0.0.1:" + serverPort;

            // 通过真实 LoginSessionService + LoginAuthenticationService 建立登录态，用于签发真实 ExecutionGrant。
            var sysUser = new com.shoppilot.backend.entity.SysUser(
                    userId, merchantId, "demo", "x", "Demo", "MERCHANT_ADMIN", "ACTIVE", "ACTIVE"
            );
            var sessions = app.getBean(LoginSessionService.class);
            var createdSession = sessions.create(sysUser, Instant.now());
            var sessionIdentity = sessions.readIdentity(createdSession.token());
            sessionKey = sessionIdentity.key();
            var identity = new ExecutionIdentity(merchantId, userId, sessionIdentity);

            var grants = app.getBean(ExecutionGrantService.class);
            var executions = app.getBean(AgentExecutionMapper.class);
            var dispatches = app.getBean(AgentModelDispatchMapper.class);

            // 按场景组现签现用真实 Grant（每组都在 210s 真实 Redis TTL 内完成），避免跨跳板长跑导致后半组 Grant 自然过期。
            Map<String, Map<String, String>> fixtures = new LinkedHashMap<>();
            Path repoRoot = Path.of("").toAbsolutePath().getParent();
            Path pythonExe = repoRoot.resolve("agent-python/.venv/Scripts/python.exe");
            Path runnerScript = repoRoot.resolve("agent-python/tests/lite04c01_cross_worker_runner.py");

            if (!scenario.equals("original")) {
                var fx = createFixture(db, executions, grants, identity, merchantId, userId, scenario);
                long id = Long.parseLong(fx.get("execution_id"));
                if (scenario.equals("sequential")) {
                    runPythonBatch(pythonExe, runnerScript, repoRoot, baseUrl, incomingKey, Map.of(scenario, fx), scenario);
                    logRows(scenario, id, dispatches);
                    var rows = dispatches.findByExecution(id);
                    assertThat(rows).extracting(AgentModelDispatchMapper.DispatchRow::transportDispatchSeq)
                            .containsExactly(0, 1, 2);
                    assertThat(rows).allSatisfy(r -> assertThat(r.dispatchStatus()).isEqualTo("USAGE_VERIFIED"));
                } else if (scenario.equals("drop")) {
                    runPythonBatch(pythonExe, runnerScript, repoRoot, baseUrl, incomingKey, Map.of("drop", fx), "drop");
                    var rows = dispatches.findByExecution(id);
                    assertThat(rows).extracting(AgentModelDispatchMapper.DispatchRow::dispatchStatus)
                            .containsExactly("USAGE_VERIFIED", "USAGE_VERIFIED");
                    assertThat(rows).extracting(AgentModelDispatchMapper.DispatchRow::stage)
                            .containsExactly("EMBEDDING", "AGENT");
                    assertThat(rows.get(0).promptTokens()).isEqualTo(8192);
                    assertThat(rows.get(0).completionTokens()).isZero();
                    logRows(scenario, id, dispatches);
                } else {
                    var guard = app.getBean(ModelDispatchGuardService.class);
                    var scope = grants.verifyModelDispatch(fx.get("grant"), fx.get("request_id"));
                    var duel = new LinkedHashMap<>(fx);
                    for (int seq : List.of(0, 1)) {
                        var claim = guard.claim(scope, fx.get("grant"), seq == 0 ? "EMBEDDING" : "AGENT", seq);
                        duel.put("token" + seq, claim.claim_token());
                    }
                    Worker worker = mode -> runPythonBatch(pythonExe, runnerScript, repoRoot, baseUrl,
                            incomingKey, Map.of("duel", duel), mode);
                    if (scenario.startsWith("legacy")) {
                        // 模拟 V007 下已并存的历史待派发行与在途或费用未知行。
                        boolean unknown = scenario.equals("legacyUnknown");
                        assertThat(db.update("""
                                UPDATE agent_model_dispatch SET dispatch_status=?, transport_dispatched=1,
                                    transport_dispatch_seq=1, billing_unknown=? WHERE execution_id=? AND call_seq=1
                                """, unknown ? "BILLING_UNKNOWN" : "DISPATCHED", unknown, id)).isOne();
                        assertThat(worker.run("duel_send0")).contains("status=EXECUTION_SCOPE_DENIED hits=0");
                        logRows(scenario, id, dispatches);
                        assertSuppressed(dispatches.findByExecution(id).get(0), duel.get("token0"));
                    } else if (scenario.equals("rollback")) {
                        // 令胜方更新时间违反原时间约束，验证同一事务的败方抑制也随之回滚。
                        db.update("""
                                UPDATE agent_model_dispatch SET claimed_at=NOW(3)+INTERVAL 1 DAY,
                                    updated_at=NOW(3)+INTERVAL 1 DAY WHERE execution_id=? AND call_seq=1
                                """, id);
                        org.junit.jupiter.api.Assertions.assertEquals(
                                com.shoppilot.backend.common.exception.ErrorCode.DATA_SERVICE_UNAVAILABLE,
                                org.junit.jupiter.api.Assertions.assertThrows(
                                        com.shoppilot.backend.common.exception.BusinessException.class, () ->
                                                guard.markDispatched(scope, fx.get("grant"), 1, duel.get("token1"))).getErrorCode());
                        logRows(scenario, id, dispatches);
                        assertThat(dispatches.findByExecution(id)).extracting(AgentModelDispatchMapper.DispatchRow::dispatchStatus)
                                .containsExactly("NOT_DISPATCHED", "NOT_DISPATCHED");
                    } else {
                        int first = scenario.startsWith("chat") || scenario.equals("lateEmbedding") ? 1 : 0;
                        if (scenario.startsWith("late")) {
                            assertThat(worker.run("duel_send" + first)).contains("status=DISPATCHED hits=1");
                            assertThat(worker.run("duel_complete" + first)).contains("status=USAGE_VERIFIED");
                            logRows(scenario, id, dispatches);
                            assertThat(worker.run("duel_send" + (1 - first))).contains("status=EXECUTION_SCOPE_DENIED hits=0");
                        } else {
                            verifyRace(db, dispatches, id, first, worker);
                        }
                        var rows = dispatches.findByExecution(id);
                        assertThat(rows.get(first).dispatchStatus()).isEqualTo("USAGE_VERIFIED");
                        assertSuppressed(rows.get(1 - first), duel.get("token" + (1 - first)));
                    }
                }
                return;
            }

            for (var group : List.of(
                    Map.entry("s1", List.of("same_call")),
                    Map.entry("s2_3", List.of("fourth_and_fifth")),
                    Map.entry("s4_5", List.of("crash_and_restart")),
                    Map.entry("s6", List.of("inflight_drop")),
                    Map.entry("s7", List.of("exec_a", "exec_b")),
                    Map.entry("s8a", List.of("burst_same_seq")),
                    Map.entry("s8b", List.of("burst_auto_seq")),
                    Map.entry("embedding", List.of("emb_race", "emb_claim", "emb_dispatch", "emb_unknown", "emb_ack"))
            )) {
                Map<String, Map<String, String>> batch = new LinkedHashMap<>();
                for (String name : group.getValue()) {
                    var fx = createFixture(db, executions, grants, identity, merchantId, userId, name);
                    batch.put(name, fx);
                    fixtures.put(name, fx);
                }
                if (group.getKey().equals("s4_5")) {
                    runPythonBatch(pythonExe, runnerScript, repoRoot, baseUrl, incomingKey, batch, "s4");
                    var crashRows = dispatches.findByExecution(Long.parseLong(batch.get("crash_and_restart").get("execution_id")));
                    assertThat(crashRows.get(0).dispatchStatus()).isEqualTo("NOT_DISPATCHED");
                    runPythonBatch(pythonExe, runnerScript, repoRoot, baseUrl, incomingKey, batch, "s5");
                } else {
                    runPythonBatch(pythonExe, runnerScript, repoRoot, baseUrl, incomingKey, batch, group.getKey());
                }
            }

            // 场景 9：显式撤销 Grant 后重放，必须被真实授权层明确拦截。
            var replayFx = createFixture(db, executions, grants, identity, merchantId, userId, "grant_replay");
            fixtures.put("grant_replay", replayFx);
            long revokedExecId = Long.parseLong(replayFx.get("execution_id"));
            long revokedConvId = Long.parseLong(replayFx.get("conversation_id"));
            grants.revoke(merchantId, userId, revokedConvId, revokedExecId);
            runPythonBatch(pythonExe, runnerScript, repoRoot, baseUrl, incomingKey, Map.of("grant_replay", replayFx), "s9");

            // 逐场景在真实 MySQL agent_model_dispatch 表核验最终持久化状态。
            for (var entry : Map.of("emb_race", "USAGE_VERIFIED", "emb_claim", "NOT_DISPATCHED",
                    "emb_dispatch", "DISPATCHED", "emb_unknown", "BILLING_UNKNOWN", "emb_ack", "DISPATCHED").entrySet()) {
                var rows = dispatches.findByExecution(Long.parseLong(fixtures.get(entry.getKey()).get("execution_id")));
                boolean success = entry.getKey().equals("emb_race");
                assertThat(rows).hasSize(success ? 5 : 1);
                var row = rows.get(0);
                assertThat(row.stage()).isEqualTo("EMBEDDING");
                assertThat(row.callSeq()).isZero();
                assertThat(row.dispatchStatus()).isEqualTo(entry.getValue());
                assertThat(row.transportDispatchSeq()).isEqualTo(entry.getKey().equals("emb_claim") ? null : Integer.valueOf(0));
                assertThat(row.promptTokens()).isEqualTo(success ? Integer.valueOf(8192) : null);
                assertThat(row.completionTokens()).isEqualTo(success ? Integer.valueOf(0) : null);
                if (success) {
                    assertThat(rows).extracting(AgentModelDispatchMapper.DispatchRow::transportDispatchSeq)
                            .containsExactly(0, 1, 2, 3, 4);
                }
                System.out.printf("EMBED_SQL %s %s rows=%d%n", entry.getKey(), row.dispatchStatus(), rows.size());
            }

            var sameCallRows = dispatches.findByExecution(Long.parseLong(fixtures.get("same_call").get("execution_id")));
            assertThat(sameCallRows).hasSize(1);
            assertThat(sameCallRows.get(0).callSeq()).isEqualTo(1);
            assertThat(sameCallRows.get(0).dispatchStatus()).isEqualTo("USAGE_VERIFIED");
            assertThat(sameCallRows.get(0).transportDispatchSeq()).isEqualTo(1);

            var fourthRows = dispatches.findByExecution(Long.parseLong(fixtures.get("fourth_and_fifth").get("execution_id")));
            assertThat(fourthRows).hasSize(4);
            assertThat(fourthRows).extracting(AgentModelDispatchMapper.DispatchRow::callSeq).containsExactly(1, 2, 3, 4);
            assertThat(fourthRows).allSatisfy(r -> assertThat(r.dispatchStatus()).isEqualTo("USAGE_VERIFIED"));

            var crashRows = dispatches.findByExecution(Long.parseLong(fixtures.get("crash_and_restart").get("execution_id")));
            assertThat(crashRows).hasSize(2);
            assertThat(crashRows.get(0).callSeq()).isEqualTo(1);
            assertThat(crashRows.get(0).dispatchStatus()).isEqualTo("SUPPRESSED");
            assertThat(crashRows.get(0).transportDispatched()).isFalse();
            assertThat(crashRows.get(0).billingUnknown()).isFalse();
            assertThat(crashRows.get(1).callSeq()).isEqualTo(2);
            assertThat(crashRows.get(1).dispatchStatus()).isEqualTo("USAGE_VERIFIED");

            var inflightRows = dispatches.findByExecution(Long.parseLong(fixtures.get("inflight_drop").get("execution_id")));
            assertThat(inflightRows).hasSize(1);
            assertThat(inflightRows.get(0).callSeq()).isEqualTo(1);
            assertThat(inflightRows.get(0).dispatchStatus()).isEqualTo("DISPATCHED");
            assertThat(inflightRows.get(0).transportDispatched()).isTrue();
            assertThat(inflightRows.get(0).transportDispatchSeq()).isEqualTo(1);

            assertThat(dispatches.findByExecution(Long.parseLong(fixtures.get("exec_a").get("execution_id")))).hasSize(4);
            assertThat(dispatches.findByExecution(Long.parseLong(fixtures.get("exec_b").get("execution_id")))).hasSize(4);

            var burstSameRows = dispatches.findByExecution(Long.parseLong(fixtures.get("burst_same_seq").get("execution_id")));
            assertThat(burstSameRows).hasSize(1);
            assertThat(burstSameRows.get(0).callSeq()).isEqualTo(1);

            var burstAutoRows = dispatches.findByExecution(Long.parseLong(fixtures.get("burst_auto_seq").get("execution_id")));
            assertThat(burstAutoRows).hasSize(4);
            assertThat(burstAutoRows).extracting(AgentModelDispatchMapper.DispatchRow::callSeq).containsExactly(1, 2, 3, 4);

            var replayRows = dispatches.findByExecution(revokedExecId);
            assertThat(replayRows).isEmpty();
        } finally {
            if (app != null) {
                try {
                    if (sessionKey != null) {
                        app.getBean(StringRedisTemplate.class).delete(sessionKey);
                    }
                    var grants = app.getBean(ExecutionGrantService.class);
                    for (int i = 0; i < createdExecutions.size(); i++) {
                        try {
                            grants.revoke(merchantId, userId, createdConversations.get(i), createdExecutions.get(i));
                        } catch (RuntimeException ignored) { }
                    }
                } finally {
                    app.close();
                }
            }
            // 仅清理本轮创建的测试数据，完整保留历史 6 笔 demo_reservation 与守卫标记。
            for (Long execId : createdExecutions) {
                db.update("DELETE FROM agent_model_dispatch WHERE execution_id=?", execId);
                db.update("DELETE FROM demo_reservation WHERE execution_id=?", execId);
                db.update("DELETE FROM agent_execution WHERE id=?", execId);
            }
            for (Long convId : createdConversations) {
                db.update("DELETE FROM conversation WHERE id=? AND title LIKE ?", convId, runPrefix + "%");
            }
            assertThat(db.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE status='RUNNING'", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM demo_reservation", Integer.class)).isEqualTo(initialReservations);
        }
    }

    private interface Worker {
        String run(String mode) throws Exception;
    }

    private void logRows(String phase, long id, AgentModelDispatchMapper mapper) {
        for (var row : mapper.findByExecution(id)) {
            System.out.printf("EMBED_SQL %s id=%d %s seq=%d transport=%s status=%s usage=%s/%s%n",
                    phase, id, row.stage(), row.callSeq(), row.transportDispatchSeq(), row.dispatchStatus(),
                    row.promptTokens(), row.completionTokens());
        }
    }

    private void assertSuppressed(AgentModelDispatchMapper.DispatchRow row, String originalToken) {
        assertThat(row.dispatchStatus()).isEqualTo("SUPPRESSED");
        assertThat(row.claimToken().equals(originalToken)).isTrue();
        assertThat(row.transportDispatched()).isFalse();
        assertThat(row.transportDispatchSeq()).isNull();
        assertThat(row.promptTokens()).isNull();
        assertThat(row.completionTokens()).isNull();
        assertThat(row.usageVerified()).isFalse();
        assertThat(row.billingUnknown()).isFalse();
    }

    private void verifyRace(JdbcTemplate db, AgentModelDispatchMapper mapper, long id, int first, Worker worker)
            throws Exception {
        int second = 1 - first;
        logRows("claimed", id, mapper);
        assertThat(mapper.findByExecution(id)).extracting(AgentModelDispatchMapper.DispatchRow::dispatchStatus)
                .containsExactly("NOT_DISPATCHED", "NOT_DISPATCHED");
        var before = mapper.findByExecution(id);
        assertThat(before.get(second).dispatchStatus()).isEqualTo("NOT_DISPATCHED");
        var pool = Executors.newFixedThreadPool(2);
        try {
            // 锁住夹具会话，确认两个真实 HTTP 请求都在等待同一行后再放行。
            db.execute("START TRANSACTION");
            var pending = new ArrayList<java.util.concurrent.Future<String>>();
            try {
                db.queryForObject("SELECT id FROM conversation WHERE id=(SELECT conversation_id FROM agent_execution WHERE id=?) FOR UPDATE",
                        Long.class, id);
                for (int seq : List.of(first, second)) {
                    pending.add(pool.submit(() -> worker.run("duel_send" + seq)));
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                    while (db.queryForList("SHOW FULL PROCESSLIST").stream()
                            .map(row -> String.valueOf(row.get("Info")).toLowerCase(java.util.Locale.ROOT))
                            .filter(sql -> sql.contains("from conversation") && sql.contains("for update")).count() < pending.size()) {
                        if (System.nanoTime() >= end) throw new AssertionError("等待派发行锁超时");
                        Thread.sleep(20);
                    }
                }
                System.out.printf("EMBED_DUEL id=%d waiting=2 first=%d%n", id, first);
            } finally {
                db.execute("ROLLBACK");
            }
            assertThat(pending.get(0).get()).contains("status=DISPATCHED hits=1");
            assertThat(pending.get(1).get()).contains("status=EXECUTION_SCOPE_DENIED hits=0");
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
        logRows("race", id, mapper);
        var rows = mapper.findByExecution(id);
        assertThat(rows.get(first).dispatchStatus()).isEqualTo("DISPATCHED");
        assertSuppressed(rows.get(second), before.get(second).claimToken());
        assertThat(worker.run("duel_complete" + first)).contains("status=USAGE_VERIFIED");
        logRows("complete", id, mapper);
        var retry = worker.run("duel_retry" + second);
        logRows("replay", id, mapper);
        assertThat(retry).contains("status=EXECUTION_SCOPE_DENIED hits=0");
        assertThat(mapper.findByExecution(id).get(second).transportDispatched()).isFalse();
    }

    private String runPythonBatch(
            Path pythonExe, Path runnerScript, Path repoRoot, String baseUrl, String incomingKey,
            Map<String, Map<String, String>> fixtures, String batch
    ) throws Exception {
        var pb = new ProcessBuilder(pythonExe.toString(), "-B", runnerScript.toString());
        pb.directory(repoRoot.resolve("agent-python").toFile());
        pb.redirectErrorStream(true);
        var process = pb.start();
        String payload = json.writeValueAsString(Map.of(
                "base_url", baseUrl,
                "service_key", incomingKey,
                "batch", batch,
                "fixtures", fixtures
        ));
        try (var out = process.getOutputStream()) {
            out.write(payload.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        String runnerOutput = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        System.out.println(runnerOutput);
        assertThat(exitCode).withFailMessage("Python cross-worker runner (%s) failed:\n%s", batch, runnerOutput).isZero();
        assertThat(runnerOutput).contains("LITE04C01_CROSS_WORKER_PASS");
        return runnerOutput;
    }

    private Map<String, String> createFixture(
            JdbcTemplate db,
            AgentExecutionMapper executions,
            ExecutionGrantService grants,
            ExecutionIdentity identity,
            long merchantId,
            long userId,
            String name
    ) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant deadline = now.plusSeconds(300);
        String requestId = UUID.randomUUID().toString();
        String clientReqId = runPrefix + name;

        java.time.LocalDateTime nowUtc = java.time.LocalDateTime.ofInstant(now, java.time.ZoneOffset.UTC);
        java.time.LocalDateTime deadlineUtc = java.time.LocalDateTime.ofInstant(deadline, java.time.ZoneOffset.UTC);

        var convKey = new org.springframework.jdbc.support.GeneratedKeyHolder();
        db.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO conversation (merchant_id, user_id, title, next_message_seq, created_at, updated_at) VALUES (?,?,?,1,?,?)",
                    java.sql.Statement.RETURN_GENERATED_KEYS
            );
            ps.setLong(1, merchantId);
            ps.setLong(2, userId);
            ps.setString(3, clientReqId);
            ps.setObject(4, nowUtc);
            ps.setObject(5, nowUtc);
            return ps;
        }, convKey);
        long convId = convKey.getKey().longValue();
        createdConversations.add(convId);

        var execKey = new org.springframework.jdbc.support.GeneratedKeyHolder();
        db.update(con -> {
            var ps = con.prepareStatement(
                    """
                    INSERT INTO agent_execution (
                        merchant_id, user_id, conversation_id, request_id, client_request_id,
                        execution_source, status, started_at, deadline_at, created_at, updated_at
                    ) VALUES (?,?,?,?,?,'CHAT_API','RUNNING',?,?,?,?)
                    """,
                    java.sql.Statement.RETURN_GENERATED_KEYS
            );
            ps.setLong(1, merchantId);
            ps.setLong(2, userId);
            ps.setLong(3, convId);
            ps.setString(4, requestId);
            ps.setString(5, clientReqId);
            ps.setObject(6, nowUtc);
            ps.setObject(7, deadlineUtc);
            ps.setObject(8, nowUtc);
            ps.setObject(9, nowUtc);
            return ps;
        }, execKey);
        long execId = execKey.getKey().longValue();
        createdExecutions.add(execId);

        LocalDate dayCn = now.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
        db.update(
                "INSERT INTO demo_reservation (execution_id, merchant_id, user_id, day_cn, chat_calls, tool_calls, cost_fen) VALUES (?,?,?,?,4,2,29)",
                execId, merchantId, userId, dayCn
        );

        AgentExecution row = executions.findOwned(merchantId, userId, convId, execId);
        var issued = grants.issue(identity, row);
        return Map.of(
                "execution_id", Long.toString(execId),
                "conversation_id", Long.toString(convId),
                "merchant_id", Long.toString(merchantId),
                "user_id", Long.toString(userId),
                "request_id", requestId,
                "grant", issued.raw()
        );
    }

    private ConfigurableApplicationContext startApp(
            String jdbcUrl, String dbPassword, int redisPort, String redisPassword,
            long merchantId, long userId, String incomingKey, String outgoingKey
    ) {
        var application = new SpringApplication(BackendJavaApplication.class);
        application.setApplicationContextFactory(new CoordinatedApplicationContextFactory());
        return application.run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=lite02_it",
                "--spring.datasource.password=" + dbPassword,
                "--spring.datasource.hikari.maximum-pool-size=16",
                "--spring.datasource.hikari.connection-timeout=30000",
                "--spring.datasource.hikari.max-lifetime=120000",
                "--execution.model-dispatch.tx-timeout-seconds=20",
                "--spring.data.redis.host=127.0.0.1",
                "--spring.data.redis.port=" + redisPort,
                "--spring.data.redis.database=15",
                "--spring.data.redis.password=" + redisPassword,
                "--spring.data.redis.timeout=20s",
                "--spring.data.redis.connect-timeout=20s",
                "--execution.agent.runtime.enabled=false",
                "--execution.recovery.enabled=false",
                "--execution.service.incoming-key=" + incomingKey,
                "--execution.service.outgoing-key=" + outgoingKey,
                "--demo.merchant-id=" + merchantId,
                "--demo.user-id=" + userId,
                "--demo.chat-limit=4",
                "--demo.tool-limit=2",
                "--demo.chat-fen=7",
                "--demo.retrieval-fen=1",
                "--demo.daily-questions=8",
                "--demo.daily-chats=100",
                "--demo.daily-fen=500"
        );
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("Missing required env: " + name);
        }
        return val;
    }
}
