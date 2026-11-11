package com.shoppilot.backend.persistence;

import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.ExecutionGrantService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 一次有序真实验收：任一业务断言失败即停止，始终精确清理自建夹具。 */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"server.address=127.0.0.1"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@ContextConfiguration(initializers=AuthP01HttpIT.ApprovedTarget.class)
class AuthP01HttpIT extends ExecutionFixture {
    private static final DateTimeFormatter TIME=new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    @LocalServerPort int port;
    @Autowired WebServerApplicationContext application;
    final List<Process> children=new ArrayList<>();
    final List<Map<String,Object>> cases=new ArrayList<>();
    final Map<String,Object> evidence=new LinkedHashMap<>();
    AgentExecutionService.StartResult positive;
    long[] originalTtls;

    static class ApprovedTarget implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override public void initialize(ConfigurableApplicationContext context) {
            var env=context.getEnvironment();
            assertThat(env.getProperty("spring.datasource.url")).startsWith("jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test?");
            assertThat(env.getProperty("spring.datasource.username")).isEqualTo("shop_pilot_auth_test");
            assertThat(env.getProperty("spring.data.redis.host")).isEqualTo("192.168.82.100");
            assertThat(env.getProperty("spring.data.redis.port")).isEqualTo("6379");
            assertThat(env.getProperty("spring.data.redis.database")).isEqualTo("15");
            assertThat(env.getProperty("execution.recovery.enabled")).isEqualTo("false");
        }
    }

    @Override @BeforeEach void fixtures() {
        verifyTarget(dataSource,jdbc,redis);
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()",String.class)).startsWith("shop_pilot_auth_test@");
        assertThat(jdbc.queryForObject("SELECT VERSION()",String.class)).startsWith("8.");
        try(var connection=redis.getConnectionFactory().getConnection()) {
            assertThat((String)connection.execute("CLIENT","INFO".getBytes(StandardCharsets.US_ASCII))).containsPattern("(?:^| )db=15(?: |$)");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'",Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()",Integer.class)).isEqualTo(123);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_execution'",Integer.class)).isEqualTo(23);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_execution' AND COLUMN_NAME='execution_source' AND DATA_TYPE='varchar' AND CHARACTER_MAXIMUM_LENGTH=32 AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL",Integer.class)).isEqualTo(1);
        super.fixtures();
    }

    @Test void productionClientTraversesRealHttpAndProtectsAllOwnedData() throws Exception {
        assertThat(Files.exists(AuthP01EnvironmentIT.EVIDENCE.resolve("preflight.json"))).isTrue();
        assertThat(application.getEnvironment().getProperty("server.address")).isEqualTo("127.0.0.1");
        assertThat(port).isPositive();
        evidence.put("java_host","127.0.0.1");evidence.put("java_port",port);
        evidence.put("rows_before",baseline);evidence.put("redis_keys_before",baselineKeys);
        positive=start("http-positive","当前执行原文😀，保留空白  ");
        originalTtls=ttl(positive);
        var before=snapshot();Instant sent=clock.instant();
        var response=invoke(arguments(positive,"production"),session.token());
        assertSuccess(response,positive,merchant,user,conversation,"当前执行原文😀，保留空白  ",sent);
        assertThat(snapshot()).isEqualTo(before);assertTtlDoesNotRenew(originalTtls,ttl(positive));
        cases.add(Map.of("name","positive","status",200,"production_client",true,"fields",13));

        for(String kind:List.of("missing-service","wrong-service","missing-grant","unknown-grant","revoked-grant",
                "execution-mismatch","conversation-mismatch","request-mismatch","login-invalid","foreign-user-execution",
                "source-other","source-null","terminal","deadline","purpose-index","purpose-unknown",
                "extra-merchant","extra-user","extra-other")) negative(kind);

        var actor=createActor(false);
        var historical=actor.start("history","历史执行的问题");finishActor(actor,historical.execution().getId());
        var current=actor.start("current","当前执行的新问题😀");
        assertThat(messageMapper.findRole(actor.merchantId,actor.conversationId,historical.execution().getId(),"USER").content()).isEqualTo("历史执行的问题");
        assertThat(messageMapper.findRole(actor.merchantId,actor.conversationId,current.execution().getId(),"USER").content()).isEqualTo("当前执行的新问题😀");
        before=snapshot();sent=clock.instant();
        response=invoke(arguments(current,"production"),actor.session.token());
        assertSuccess(response,current,actor.merchantId,actor.userId,actor.conversationId,"当前执行的新问题😀",sent);
        assertThat(snapshot()).isEqualTo(before);
        cases.add(Map.of("name","execution-message-association","status",200,"production_client",true,"historical_user_retained",true));

        long[] finalTtls=ttl(positive);assertTtlDoesNotRenew(originalTtls,finalTtls);
        evidence.put("positive_ttl_before_ms",originalTtls);evidence.put("positive_ttl_after_ms",finalTtls);
        evidence.put("positive_count",1);evidence.put("negative_count",19);evidence.put("association_count",1);
        evidence.put("http_requests",cases.size());evidence.put("all_business_assertions_passed",true);
    }

    private void negative(String kind) throws Exception {
        var actor=createActor(false);Long oldId=null;
        if(kind.equals("execution-mismatch")) {
            var old=actor.start("old","同用户旧执行");oldId=old.execution().getId();finishActor(actor,oldId);
        }
        var run=actor.start("negative",kind+" 的当前问题");
        var args=arguments(run,"production");
        @SuppressWarnings("unchecked") var body=(Map<String,Object>)args.get("body");
        String expected="EXECUTION_GRANT_INVALID";int status=403;
        switch(kind) {
            case "missing-service" -> {args.put("mode","raw");args.put("drop_headers",List.of("X-Service-Key"));status=401;expected="SERVICE_AUTH_FAILED";}
            case "wrong-service" -> {args.put("mode","raw");args.put("wrong_service_key",true);status=401;expected="SERVICE_AUTH_FAILED";}
            case "missing-grant" -> {args.put("mode","raw");args.put("drop_headers",List.of("X-Execution-Grant"));}
            case "unknown-grant" -> {
                byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);
                String raw=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                assertThat(redis.hasKey(PREFIX+"grant:"+ExecutionGrantService.digest(raw))).isFalse();args.put("grant",raw);
            }
            case "revoked-grant" -> grants.revoke(actor.merchantId,actor.userId,actor.conversationId,run.execution().getId());
            case "execution-mismatch" -> {body.put("execution_id",oldId.toString());expected="EXECUTION_SCOPE_DENIED";}
            case "conversation-mismatch" -> {body.put("conversation_id",Long.toString(createActor(false).conversationId));expected="EXECUTION_SCOPE_DENIED";}
            case "request-mismatch" -> {args.put("request_id",UUID.randomUUID().toString());expected="EXECUTION_SCOPE_DENIED";}
            case "login-invalid" -> sessions.logout(actor.session.token());
            case "foreign-user-execution" -> {
                var other=createActor(false);var foreign=other.start("foreign","其他用户的问题");
                body.put("execution_id",foreign.execution().getId().toString());expected="EXECUTION_SCOPE_DENIED";
            }
            case "source-other", "source-null" -> assertThat(jdbc.update("UPDATE agent_execution SET execution_source=? WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?",
                    kind.equals("source-null")?null:"MANUAL",run.execution().getId(),actor.merchantId,actor.userId,actor.conversationId)).isEqualTo(1);
            case "terminal" -> assertThat(jdbc.update("UPDATE agent_execution SET status='FAILED',finished_at=? WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?",
                    utc(clock.instant()),run.execution().getId(),actor.merchantId,actor.userId,actor.conversationId)).isEqualTo(1);
            case "deadline" -> assertThat(jdbc.update("UPDATE agent_execution SET started_at=?,deadline_at=? WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?",
                    utc(clock.instant().minusSeconds(300)),utc(clock.instant().minusSeconds(1)),run.execution().getId(),actor.merchantId,actor.userId,actor.conversationId)).isEqualTo(1);
            case "purpose-index", "purpose-unknown" -> {args.put("mode","raw");body.put("purpose",kind.equals("purpose-index")?"INDEX":"UNKNOWN");expected="EXECUTION_SCOPE_DENIED";}
            case "extra-merchant", "extra-user", "extra-other" -> {
                args.put("mode","raw");body.put(kind.equals("extra-merchant")?"merchant_id":kind.equals("extra-user")?"user_id":"question","untrusted");
                status=400;expected="PARAM_INVALID";
            }
            default -> throw new IllegalArgumentException("未知测试场景");
        }
        var before=snapshot();var ttls=namespaceTtls();
        var response=invoke(args,actor.session.token());
        assertThat(response.get("status").asInt()).as(kind).isEqualTo(status);
        assertThat(response.get("envelope").get("code").asString()).as(kind).isEqualTo(expected);
        String errorId=response.get("response_request_id").asString();
        assertThat(errorId).isNotEqualTo(args.get("request_id")).isNotEqualTo(run.execution().getRequestId());
        assertThat(response.get("envelope").get("requestId").asString()).isEqualTo(errorId);
        assertThat(snapshot()).as("失败请求不得修改状态、消息、序号或任何授权").isEqualTo(before);
        assertNamespaceTtls(ttls);
        cases.add(Map.of("name",kind,"status",status,"code",expected,"state_unchanged",true,"unverified_id_rejected",true));
    }

    private Map<String,Object> arguments(AgentExecutionService.StartResult run,String mode) {
        var args=new LinkedHashMap<String,Object>();args.put("mode",mode);args.put("grant",run.grant().raw());
        args.put("request_id",run.execution().getRequestId());args.put("body",new LinkedHashMap<>(Map.of("purpose","CHAT",
                "execution_id",run.execution().getId().toString(),"conversation_id",run.execution().getConversationId().toString())));
        return args;
    }

    private JsonNode invoke(Map<String,Object> args,String loginToken) throws Exception {
        args.put("scan_secrets",List.of(loginToken));
        Path pythonRoot=Path.of("../agent-python").toRealPath();
        var builder=new ProcessBuilder(pythonRoot.resolve(".venv/Scripts/python.exe").toString(),"tests/real_p01_runner.py");
        builder.directory(pythonRoot.toFile());builder.redirectErrorStream(true);
        builder.environment().put("JAVA_INTERNAL_BASE_URL","http://127.0.0.1:"+port);
        builder.environment().put("PYTHONPATH",pythonRoot.toString());builder.environment().put("PYTHONIOENCODING","utf-8");
        Process process=builder.start();children.add(process);
        try {
            try(var input=process.getOutputStream()){input.write(json.writeValueAsBytes(args));}
            assertThat(process.waitFor(30,TimeUnit.SECONDS)).as("Python Runner 必须按时退出").isTrue();
            String output=new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as("Python Runner 已脱敏的结果：%s",output).isZero();
            var result=json.readTree(output);assertThat(result.get("ok").asBoolean()).isTrue();
            assertThat(result.get("requests").asInt()).isEqualTo(1);assertThat(result.get("lifespan_closed").asBoolean()).isTrue();
            return result;
        } finally {
            if(process.isAlive()){process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);}
            process.getInputStream().close();process.getErrorStream().close();
        }
    }

    private void assertSuccess(JsonNode response,AgentExecutionService.StartResult run,long m,long u,long c,String question,Instant before) {
        assertThat(response.get("status").asInt()).isEqualTo(200);var envelope=response.get("envelope");var data=envelope.get("data");
        assertThat(envelope.get("code").asString()).isEqualTo("OK");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("purpose","merchant_id","user_id","execution_id","conversation_id","requestId",
                "question","allowed_actions","deadline_at","grant_expires_at","server_time","time_policy","statistics_policy");
        assertThat(data.get("purpose").asString()).isEqualTo("CHAT");assertThat(data.get("merchant_id").asString()).isEqualTo(Long.toString(m));
        assertThat(data.get("user_id").asString()).isEqualTo(Long.toString(u));assertThat(data.get("execution_id").asString()).isEqualTo(run.execution().getId().toString());
        assertThat(data.get("conversation_id").asString()).isEqualTo(Long.toString(c));assertThat(data.get("question").asString()).isEqualTo(question);
        assertThat(data.get("requestId").asString()).isEqualTo(run.execution().getRequestId());
        assertThat(envelope.get("requestId").asString()).isEqualTo(run.execution().getRequestId());
        assertThat(response.get("response_request_id").asString()).isEqualTo(run.execution().getRequestId());
        assertThat(data.get("deadline_at").asString()).isEqualTo(TIME.format(run.execution().getDeadlineAt()));
        var stored=json.readTree(redis.opsForValue().get(PREFIX+"grant:"+ExecutionGrantService.digest(run.grant().raw())));
        assertThat(data.get("grant_expires_at").asString()).isEqualTo(stored.get("expiresAt").asString());
        var actions=new ArrayList<String>();data.get("allowed_actions").forEach(n->actions.add(n.asString()));
        assertThat(actions).containsExactlyInAnyOrderElementsOf(ExecutionGrantService.ACTIONS);
        assertThat(Instant.parse(data.get("server_time").asString())).isBetween(before,clock.instant());
        assertThat(data.get("time_policy").isNull()).isTrue();assertThat(data.get("statistics_policy").isNull()).isTrue();
        var row=executionMapper.findOwned(m,u,c,run.execution().getId());assertThat(row.getExecutionSource()).isEqualTo("CHAT_API");
        assertThat(row.getStatus()).isEqualTo("RUNNING");assertThat(clock.instant()).isBefore(row.getDeadlineAt());
    }

    private Map<String,Object> snapshot() throws Exception {
        return Map.of("executions",jdbc.queryForList("SELECT * FROM agent_execution WHERE merchant_id=? ORDER BY id",merchant),
                "messages",jdbc.queryForList("SELECT * FROM chat_message WHERE merchant_id=? ORDER BY id",merchant),
                "conversations",jdbc.queryForList("SELECT * FROM conversation WHERE merchant_id=? ORDER BY id",merchant),"redis",namespaceHashes());
    }
    private Map<String,String> namespaceHashes() throws Exception {
        var result=new TreeMap<String,String>();
        try(var keys=redis.scan(ScanOptions.scanOptions().match(PREFIX+"*").count(100).build())) {
            while(keys.hasNext()){String key=keys.next();String value=redis.opsForValue().get(key);result.put(hash(key),value==null?"missing":hash(value));}
        }
        return result;
    }
    private Map<String,Long> namespaceTtls() {
        var result=new TreeMap<String,Long>();
        try(var keys=redis.scan(ScanOptions.scanOptions().match(PREFIX+"*").count(100).build())){while(keys.hasNext()){String key=keys.next();result.put(key,redis.getExpire(key,TimeUnit.MILLISECONDS));}}
        return result;
    }
    private void assertNamespaceTtls(Map<String,Long> before) {
        for(var entry:before.entrySet())assertThat(redis.getExpire(entry.getKey(),TimeUnit.MILLISECONDS))
                .as("读取上下文不得续期授权或登录态").isPositive().isLessThanOrEqualTo(entry.getValue());
    }
    private long[] ttl(AgentExecutionService.StartResult run) {
        return new long[]{redis.getExpire(PREFIX+"grant:"+ExecutionGrantService.digest(run.grant().raw()),TimeUnit.MILLISECONDS),
                redis.getExpire(PREFIX+"reverse:"+run.execution().getId(),TimeUnit.MILLISECONDS)};
    }
    private void assertTtlDoesNotRenew(long[] before,long[] after) {
        for(int i=0;i<2;i++){assertThat(before[i]).isPositive().isLessThanOrEqualTo(210000);assertThat(after[i]).isPositive().isLessThanOrEqualTo(before[i]);}
    }
    private static String hash(String value) throws Exception {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
    private void finishActor(TestActor actor,long id) {
        service.finish(actor.identity,new FinishExecutionCommand(actor.conversationId,id,"FAILED",null,null,null,null,null,null,null,null,"MODEL_CALL_FAILED",null));
    }

    @Override @AfterEach void cleanup() {
        try {
            for(Process child:children)if(child.isAlive()){child.destroyForcibly();assertThat(child.waitFor(5,TimeUnit.SECONDS)).isTrue();}
            assertThat(children.stream().noneMatch(Process::isAlive)).isTrue();
            application.getWebServer().stop();evidence.put("python_processes_alive",0);evidence.put("web_server_stopped",true);
            super.cleanup();
            evidence.put("rows_after",counts());evidence.put("redis_keys_after",redisSize());
            evidence.put("namespace_empty",namespaceHashes().isEmpty());
            assertThat(counts()).isEqualTo(baseline);assertThat(redisSize()).isEqualTo(baselineKeys);assertThat(namespaceHashes()).isEmpty();
        } catch(Exception failure){throw new AssertionError("真实 HTTP 验收清理失败",failure);}
        finally {
            evidence.put("cases",cases);
            try {Files.createDirectories(AuthP01EnvironmentIT.EVIDENCE);Files.writeString(AuthP01EnvironmentIT.EVIDENCE.resolve("http-results.json"),json.writeValueAsString(evidence),StandardCharsets.UTF_8);}
            catch(Exception failure){throw new AssertionError("写入脱敏验收证据失败",failure);}
        }
    }
}
