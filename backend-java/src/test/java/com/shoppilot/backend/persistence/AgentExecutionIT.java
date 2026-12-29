package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.*;
import com.shoppilot.backend.dto.*;
import com.shoppilot.backend.mapper.*;
import com.shoppilot.backend.service.*;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Statement;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgentExecutionIT extends ExecutionFixture {
    @ParameterizedTest @ValueSource(strings={"TOOLS","CONTEXT"})
    void f3RejectsUntrustedFactsWithoutAnyPersistentChange(String kind) {
        var run=start("untrusted-facts","原文");long id=run.execution().getId();
        String context="""
                {"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-08T16:00:00.000Z",
                 "time_zone":"Asia/Shanghai","refund_basis":"SUCCEEDED_AT"}
                """;
        String tools="""
                [{"call_id":"untrusted","tool_name":"get_refund_summary",
                  "arguments":{"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-08T16:00:00.000Z","time_zone":"Asia/Shanghai"},
                  "result":{"interval":{"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-08T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},
                            "currency":"CNY","basis":"SUCCEEDED_AT","refund_amount":"12.34","refund_count":"2","refunded_order_count":"1","has_data":true},
                  "status":"SUCCEEDED","duration_ms":"5","error_code":null}]
                """;
        var command=new FinishExecutionCommand(conversation,id,"SUCCEEDED","不能采信","COMPLETE",null,null,null,"[]",
                kind.equals("TOOLS")?tools:"[]",kind.equals("CONTEXT")?context:null,null,null);
        assertThat(command.validate(json,clock)).as("先通过结构校验，不能把 DTO 错误误算为可信性拒绝").isNotNull();
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant);
        var beforeConversation=jdbc.queryForMap("SELECT * FROM conversation WHERE id=? AND merchant_id=?",conversation,merchant);
        var beforeMessages=jdbc.queryForList("SELECT * FROM chat_message WHERE execution_id=? ORDER BY id",id);
        expect(()->service.finish(identity,command),ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant)).isEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT * FROM conversation WHERE id=? AND merchant_id=?",conversation,merchant)).isEqualTo(beforeConversation);
        assertThat(jdbc.queryForList("SELECT * FROM chat_message WHERE execution_id=? ORDER BY id",id)).isEqualTo(beforeMessages);
        var row=executionMapper.findOwned(merchant,user,conversation,id);
        assertThat(row.getStatus()).isEqualTo("RUNNING");assertThat(row.getToolCalls()).isNull();assertThat(row.getResolvedContext()).isNull();
        assertThat(messageMapper.findRole(merchant,conversation,id,"ASSISTANT")).isNull();
    }

    @ParameterizedTest @ValueSource(strings={"NULL","NORMALIZED_EMPTY"})
    void f3EmptyFactsPersistWithoutInventingUsage(String kind) {
        var run=start("empty-facts","原文");long id=run.execution().getId();
        var command=new FinishExecutionCommand(conversation,id,"SUCCEEDED","合法答复","COMPLETE",null,null,null,null,
                kind.equals("NULL")?null:" [ \n ] ",null,null,null);
        assertThat(service.finish(identity,command).execution().getStatus()).isEqualTo("SUCCEEDED");
        var row=executionMapper.findOwned(merchant,user,conversation,id);
        assertThat(row.getToolCalls()).isEqualTo(kind.equals("NULL")?null:"[]");assertThat(row.getResolvedContext()).isNull();
        assertThat(row.getPromptTokens()).isNull();assertThat(row.getCompletionTokens()).isNull();
        assertThat(messageMapper.findRole(merchant,conversation,id,"ASSISTANT").content()).isEqualTo("合法答复");
        assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=?",Long.class,conversation,merchant)).isEqualTo(3L);
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void executionOwnershipRejectsStartAndFinishWithoutWrites(boolean otherMerchant) {
        var run=start("owned","原文");var actor=createActor(otherMerchant);
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?",run.execution().getId());
        var beforeConversations=jdbc.queryForList("SELECT * FROM conversation WHERE id IN (?,?) ORDER BY id",conversation,actor.conversationId);
        var beforeMessages=jdbc.queryForList("SELECT * FROM chat_message WHERE execution_id=? ORDER BY id",run.execution().getId());
        var beforeCounts=counts();
        expect(()->service.start(actor.identity,new StartExecutionCommand(conversation,"foreign","非法")),ErrorCode.RESOURCE_NOT_FOUND);
        expect(()->service.finish(actor.identity,new FinishExecutionCommand(conversation,run.execution().getId(),"SUCCEEDED","非法","COMPLETE",null,null,null,null,null,null,null,null)),ErrorCode.RESOURCE_NOT_FOUND);
        expect(()->service.finish(actor.identity,new FinishExecutionCommand(actor.conversationId,run.execution().getId(),"SUCCEEDED","非法","COMPLETE",null,null,null,null,null,null,null,null)),ErrorCode.RESOURCE_NOT_FOUND);
        assertThat(counts()).isEqualTo(beforeCounts);
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?",run.execution().getId())).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM conversation WHERE id IN (?,?) ORDER BY id",conversation,actor.conversationId)).isEqualTo(beforeConversations);
        assertThat(jdbc.queryForList("SELECT * FROM chat_message WHERE execution_id=? ORDER BY id",run.execution().getId())).isEqualTo(beforeMessages);
        assertThat(actor.start("allowed","合法").execution().getExecutionSource()).isEqualTo("CHAT_API");
    }

    @ParameterizedTest @ValueSource(strings={"SAME_USER","OTHER_USER","OTHER_MERCHANT"})
    void clientRequestKeyIsScopedToOwnedConversation(String scope) {
        var first=start("shared:key","原文");
        var second=scope.equals("SAME_USER")?startIn(createConversation(),"shared:key","原文"):
                createActor(scope.equals("OTHER_MERCHANT")).start("shared:key","原文");
        assertThat(second.execution().getId()).isNotEqualTo(first.execution().getId());
        assertThat(second.execution().getClientRequestId()).isEqualTo(first.execution().getClientRequestId());
        assertThat(second.execution().getConversationId()).isNotEqualTo(conversation);
        assertThat(second.execution().getMerchantId().equals(merchant)).isEqualTo(!scope.equals("OTHER_MERCHANT"));
        assertThat(second.execution().getUserId().equals(user)).isEqualTo(scope.equals("SAME_USER"));
        for(var run:List.of(first,second)) {
            var row=run.execution();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE id=? AND merchant_id=? AND user_id=? AND execution_source='CHAT_API'",Long.class,row.getId(),row.getMerchantId(),row.getUserId())).isEqualTo(1L);
            assertThat(jdbc.queryForList("SELECT seq_no FROM chat_message WHERE execution_id=?",Long.class,row.getId())).containsExactly(1L);
            assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=?",Long.class,row.getConversationId())).isEqualTo(2L);
        }
    }

    @Test void oldExplicitColumnInsertDefaultsToNullAndV14KeepsItsHistory() {
        Instant now=clock.instant();long id=insert("INSERT INTO agent_execution (merchant_id,user_id,conversation_id,client_request_id,request_id,status,started_at,deadline_at) VALUES (?,?,?,?,?,'RUNNING',?,?)",
                merchant,user,conversation,"legacy",UUID.randomUUID().toString(),utc(now),utc(now.plusSeconds(180)));
        assertThat(executionMapper.findOwned(merchant,user,conversation,id).getExecutionSource()).isNull();
        assertThat(messageMapper.insert(new com.shoppilot.backend.entity.ChatMessage(null,merchant,conversation,id,1L,"USER","历史原文","COMPLETE",null,null,null))).isEqualTo(1);
        assertThat(historyService.messages(merchant,user,conversation,MessageListQuery.parse(null,null)).items()).extracting("content").containsExactly("历史原文");
    }
    @Test void startAndFinishArePersistedAndV14CanReadThem() {
        var start=start("first","  原文😀  ");var stored=executionMapper.findOwned(merchant,user,conversation,start.execution().getId());
        assertThat(stored.getExecutionSource()).isEqualTo("CHAT_API");assertThat(stored.getDeadlineAt()).isEqualTo(stored.getStartedAt().plusSeconds(180));
        assertThat(jdbc.queryForObject("SELECT execution_source FROM agent_execution WHERE id=? AND merchant_id=?",String.class,stored.getId(),merchant)).isEqualTo("CHAT_API");
        assertThat(stored.getCreatedAt()).isNotNull();assertThat(messageMapper.findRole(merchant,conversation,stored.getId(),"USER").content()).isEqualTo("  原文😀  ");
        var result=service.finish(identity,new FinishExecutionCommand(conversation,stored.getId(),"SUCCEEDED","答复😀","COMPLETE",null,null,null,"[]","[]",null,null,null));
        assertThat(result.execution().getStatus()).isEqualTo("SUCCEEDED");assertThat(result.grantRevoked()).isTrue();
        var history=historyService.messages(merchant,user,conversation,MessageListQuery.parse(null,null));
        assertThat(history.items()).extracting("seqNo").containsExactly("1","2");
        service.finish(identity,new FinishExecutionCommand(conversation,stored.getId(),"FAILED",null,null,null,null,null,null,null,null,"MODEL_CALL_FAILED",null));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id=? AND execution_id=?",Long.class,merchant,stored.getId())).isEqualTo(2L);
    }
    @Test void exactIdempotencyDoesNotCreateSecondUser() {
        var start=start("Case:key","Aé ");
        expect(()->start("Case:key","Aé "),ErrorCode.EXECUTION_ALREADY_EXISTS);
        expect(()->start("Case:key","aé "),ErrorCode.REQUEST_CONTENT_CONFLICT);
        expect(()->start("Case:key","Aé"),ErrorCode.REQUEST_CONTENT_CONFLICT);
        expect(()->start("Case:key","Ae\u0301 "),ErrorCode.REQUEST_CONTENT_CONFLICT);
        expect(()->start("another","x"),ErrorCode.CONVERSATION_BUSY);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id=? AND execution_id=?",Long.class,merchant,start.execution().getId())).isEqualTo(1L);
    }
    @Test void twoIndependentServiceInstancesCannotCreateTwoRunningExecutions() throws Exception {
        var other=new AgentExecutionService(conversations,executionMapper,messageMapper,authentication,grants,clock,json,manager);
        var gate=new CountDownLatch(1);var pool=resources.pool(2);
        try {
            var a=pool.submit(()->concurrentStart(service,"a",conversation,gate));var b=pool.submit(()->concurrentStart(other,"b",conversation,gate));gate.countDown();
            assertThat(List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS))).containsExactlyInAnyOrder("CREATED","CONVERSATION_BUSY");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE merchant_id=? AND conversation_id=? AND status='RUNNING'",Long.class,merchant,conversation)).isEqualTo(1L);
        } finally {resources.stopWorkers();}
    }
    @Test void differentConversationsCanRunIndependently() throws Exception {
        long second=createConversation();var gate=new CountDownLatch(1);var pool=resources.pool(2);
        try {var a=pool.submit(()->concurrentStart(service,"a",conversation,gate));var b=pool.submit(()->concurrentStart(service,"b",second,gate));gate.countDown();
            assertThat(List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS))).containsOnly("CREATED");
        } finally {resources.stopWorkers();}
    }
    @Test void actualUniqueMessageFailureRollsBackExecutionAndCounter() {
        var original=start("old","x");finishFailed(original.execution().getId());
        jdbc.update("UPDATE conversation SET next_message_seq=1 WHERE id=? AND merchant_id=? AND user_id=?",conversation,merchant,user);
        expect(()->start("new","x"),ErrorCode.DATA_SERVICE_UNAVAILABLE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE merchant_id=? AND conversation_id=?",Long.class,merchant,conversation)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=? AND user_id=?",Long.class,conversation,merchant,user)).isEqualTo(1L);
    }
    @Test void nullSourceRunningRemainsUntouchedAndBlocksNewRun() {
        var old=start("old","x");expire(old.execution().getId(),null);
        expect(()->start("new","x"),ErrorCode.CONVERSATION_BUSY);
        assertThat(executionMapper.findOwned(merchant,user,conversation,old.execution().getId()).getStatus()).isEqualTo("RUNNING");
    }
    @Test void differentConversationsReachInsertTogetherWithoutMissingKeyRangeLocks() throws Exception {
        long second=createConversation();var beforeInsert=new CyclicBarrier(2);var mapper=mock(AgentExecutionMapper.class,delegatesTo(executionMapper));
        doAnswer(call->{beforeInsert.await(2,TimeUnit.SECONDS);return executionMapper.insert(call.getArgument(0));}).when(mapper).insert(any());
        var instance=new AgentExecutionService(conversations,mapper,messageMapper,authentication,grants,clock,json,manager);
        var pool=resources.pool(2);var gate=new CountDownLatch(1);
        try {
            var a=pool.submit(()->concurrentStart(instance,"gap-a",conversation,gate));var b=pool.submit(()->concurrentStart(instance,"gap-b",second,gate));gate.countDown();
            assertThat(List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS))).containsOnly("CREATED");
            for(long c:List.of(conversation,second)) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE merchant_id=? AND conversation_id=? AND status='RUNNING' AND execution_source='CHAT_API'",Long.class,merchant,c)).isEqualTo(1L);
                assertThat(jdbc.queryForList("SELECT seq_no FROM chat_message WHERE merchant_id=? AND conversation_id=?",Long.class,merchant,c)).containsExactly(1L);
                assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=?",Long.class,c,merchant)).isEqualTo(2L);
            }
        } finally {resources.stopWorkers();}
    }
    @ParameterizedTest @ValueSource(booleans={true,false})
    void waitingStartSeesCommittedFirstExecutionAfterConversationLock(boolean sameKey) throws Exception {
        var firstLocked=new CountDownLatch(1);var secondEntering=new CountDownLatch(1);
        var firstMapper=mock(ConversationMapper.class,delegatesTo(conversations));
        doAnswer(call->{var row=conversations.lockOwned(merchant,user,conversation);firstLocked.countDown();
            assertThat(secondEntering.await(2,TimeUnit.SECONDS)).isTrue();return row;}).when(firstMapper).lockOwned(merchant,user,conversation);
        var secondMapper=mock(ConversationMapper.class,delegatesTo(conversations));
        doAnswer(call->{secondEntering.countDown();return conversations.lockOwned(merchant,user,conversation);}).when(secondMapper).lockOwned(merchant,user,conversation);
        var first=new AgentExecutionService(firstMapper,executionMapper,messageMapper,authentication,grants,clock,json,manager);
        var second=new AgentExecutionService(secondMapper,executionMapper,messageMapper,authentication,grants,clock,json,manager);
        var pool=resources.pool(2);var gate=new CountDownLatch(0);
        try {
            var a=pool.submit(()->concurrentStart(first,"first",conversation,gate));assertThat(firstLocked.await(2,TimeUnit.SECONDS)).isTrue();
            var b=pool.submit(()->concurrentStart(second,sameKey?"first":"second",conversation,gate));
            assertThat(a.get(10,TimeUnit.SECONDS)).isEqualTo("CREATED");
            assertThat(b.get(10,TimeUnit.SECONDS)).isEqualTo(sameKey?"EXECUTION_ALREADY_EXISTS":"CONVERSATION_BUSY");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE merchant_id=? AND conversation_id=?",Long.class,merchant,conversation)).isEqualTo(1L);
            assertThat(jdbc.queryForList("SELECT seq_no FROM chat_message WHERE merchant_id=? AND conversation_id=?",Long.class,merchant,conversation)).containsExactly(1L);
            assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=?",Long.class,conversation,merchant)).isEqualTo(2L);
        } finally {resources.stopWorkers();}
    }
    @ParameterizedTest @ValueSource(longs={0,1})
    void javaAcceptanceRejectsLateFinishAndRollsBackMessageAndSequence(long offset) {
        var run=start("late-java-clock","原文");long id=run.execution().getId();
        var stored=executionMapper.findOwned(merchant,user,conversation,id);
        assertThat(stored.getDeadlineAt()).isEqualTo(stored.getStartedAt().plusSeconds(180));
        var time=new java.util.concurrent.atomic.AtomicReference<>(stored.getStartedAt().plusMillis(1));
        var controlled=mock(Clock.class);when(controlled.instant()).thenAnswer(call->time.get());
        var mapper=mock(ConversationMapper.class,delegatesTo(conversations));
        doAnswer(call->{
            int changed=conversations.advanceSequence(merchant,user,conversation,3L,time.get());
            time.set(stored.getDeadlineAt().plusMillis(offset));return changed;
        }).when(mapper).advanceSequence(eq(merchant),eq(user),eq(conversation),eq(3L),any());
        var finishing=new AgentExecutionService(mapper,executionMapper,messageMapper,authentication,grants,controlled,json,manager);
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant);
        var beforeConversation=jdbc.queryForMap("SELECT * FROM conversation WHERE id=? AND merchant_id=?",conversation,merchant);
        var command=new FinishExecutionCommand(conversation,id,"SUCCEEDED","迟到答复","COMPLETE",null,null,null,"[]","[]",null,null,null);
        expect(()->finishDiagnosed(finishing,command,time),ErrorCode.AGENT_TIMEOUT);
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant)).isEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT * FROM conversation WHERE id=? AND merchant_id=?",conversation,merchant)).isEqualTo(beforeConversation);
        assertThat(messageMapper.findRole(merchant,conversation,id,"ASSISTANT")).isNull();
        assertThat(jdbc.queryForList("SELECT seq_no FROM chat_message WHERE merchant_id=? AND conversation_id=?",Long.class,merchant,conversation)).containsExactly(1L);
        assertThat(finishing.recoverOne(candidate(id))).isTrue();
        assertThat(finishing.finish(identity,command).execution().getStatus()).isEqualTo("INTERRUPTED");
        assertThat(executionMapper.findOwned(merchant,user,conversation,id).getFinishedAt()).isEqualTo(stored.getDeadlineAt().plusMillis(offset));
        assertThat(messageMapper.findRole(merchant,conversation,id,"ASSISTANT")).isNull();
        assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=?",Long.class,conversation,merchant)).isEqualTo(2L);
    }
    @ParameterizedTest @ValueSource(longs={-3600,3600})
    void javaAcceptanceSucceedsBeforeDeadlineDespiteDatabaseClockOffset(long offset) {
        var run=start("offset-clock","原文");long id=run.execution().getId();
        var databaseNow=jdbc.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class).toInstant(ZoneOffset.UTC);
        var started=databaseNow.plusSeconds(offset);var deadline=started.plusSeconds(180);
        jdbc.update("UPDATE agent_execution SET started_at=?,deadline_at=? WHERE id=? AND merchant_id=? AND user_id=?",utc(started),utc(deadline),id,merchant,user);
        var time=new java.util.concurrent.atomic.AtomicReference<>(started.plusSeconds(1));
        var controlled=mock(Clock.class);when(controlled.instant()).thenAnswer(call->time.get());
        var finishing=new AgentExecutionService(conversations,executionMapper,messageMapper,authentication,grants,controlled,json,manager);
        var command=new FinishExecutionCommand(conversation,id,"SUCCEEDED","答复","COMPLETE",null,null,null,"[]","[]",null,null,null);
        assertThat(finishDiagnosed(finishing,command,time).execution().getStatus()).isEqualTo("SUCCEEDED");
        var row=executionMapper.findOwned(merchant,user,conversation,id);
        assertThat(row.getStartedAt()).isEqualTo(started);assertThat(row.getDeadlineAt()).isEqualTo(deadline);
        assertThat(row.getFinishedAt()).isEqualTo(time.get());assertThat(row.getDurationMs()).isEqualTo(1000L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT'",Long.class,id)).isEqualTo(1L);
        assertThat(jdbc.queryForList("SELECT seq_no FROM chat_message WHERE merchant_id=? AND conversation_id=? ORDER BY seq_no",Long.class,merchant,conversation)).containsExactly(1L,2L);
        assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=?",Long.class,conversation,merchant)).isEqualTo(3L);
        assertThat(finishing.recoverOne(candidate(id))).isFalse();
        assertThat(executionMapper.findOwned(merchant,user,conversation,id).getStatus()).isEqualTo("SUCCEEDED");
    }
    private AgentExecutionService.FinishResult finishDiagnosed(AgentExecutionService instance,FinishExecutionCommand command,
            java.util.concurrent.atomic.AtomicReference<Instant> time) {
        try {
            var result=instance.finish(identity,command);System.out.println("F2 Finish 返回="+result.execution().getStatus());return result;
        } catch(BusinessException failure) {System.out.println("F2 Finish 异常="+failure.getErrorCode());throw failure;}
        finally {
            resources.attempt("F2 无敏感信息诊断 execution="+command.executionId(),()->{
                var row=executionMapper.findOwned(merchant,user,conversation,command.executionId());
                var db=jdbc.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class).toInstant(ZoneOffset.UTC);
                System.out.println("F2 execution="+row.getId()+", started="+row.getStartedAt()+", deadline="+row.getDeadlineAt()+", Java="+time.get()+", MySQL="+db
                        +", Java减MySQL毫秒="+Duration.between(db,time.get()).toMillis()+", status="+row.getStatus()+", finished="+row.getFinishedAt()
                        +", assistant="+jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT'",Long.class,row.getId())
                        +", next_seq="+jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=?",Long.class,conversation,merchant));
            });
        }
    }
    private String concurrentStart(AgentExecutionService instance,String key,long target,CountDownLatch gate) throws Exception {
        gate.await();try{var run=instance.start(identity,new StartExecutionCommand(target,key,"并发"));ownedExecutions.put(run.execution().getId(),target);return "CREATED";}catch(BusinessException e){return e.getErrorCode().name();}
    }
}

/** 所有写入都限于本轮生成的商家、用户、会话和执行，Schema不满足时不创建夹具。 */
@org.springframework.test.context.ContextConfiguration(initializers = IntegrationEndpoint.Business.class)
@ActiveProfiles("auth-integration")
@SpringBootTest
abstract class ExecutionFixture {
    @org.junit.jupiter.api.extension.RegisterExtension
    final FixtureCleanup resources = new FixtureCleanup();
    static final String PREFIX="shop-pilot:test:execution:"+UUID.randomUUID()+":";
    @org.junit.jupiter.api.extension.RegisterExtension
    static final RedisTestRun.Suite redisSuite = new RedisTestRun.Suite(PREFIX);
    static final Set<String> TABLES=Set.of("merchant","sys_user","product","orders","order_item","refund","conversation","agent_execution","chat_message","knowledge_document");
    @Autowired JdbcTemplate jdbc;
    @Autowired HikariDataSource dataSource;
    @Autowired StringRedisTemplate redis;
    @Autowired AgentExecutionService service;
    @Autowired AgentExecutionMapper executionMapper;
    @Autowired ChatMessageMapper messageMapper;
    @Autowired ConversationMapper conversations;
    @Autowired ConversationService historyService;
    @Autowired ExecutionGrantService grants;
    @Autowired ExecutionRecoveryService recovery;
    @Autowired LoginSessionService sessions;
    @Autowired LoginAuthenticationService authentication;
    @Autowired SysUserMapper users;
    @Autowired PasswordEncoder encoder;
    @Autowired Clock clock;
    @Autowired JsonMapper json;
    @Autowired PlatformTransactionManager manager;
    long merchant,user,conversation;
    String name;
    ExecutionIdentity identity;
    LoginSessionService.CreatedSession session;
    final List<Long> ownedConversations=new ArrayList<>();
    final Map<Long,Long> ownedExecutions=new ConcurrentHashMap<>();
    final List<TestActor> ownedActors=new ArrayList<>();
    Map<String,Long> baseline;
    Long baselineKeys;

    @DynamicPropertySource static void namespaced(DynamicPropertyRegistry r) {
        r.add("auth.redis-key-prefix",()->PREFIX+"login:");r.add("execution.grant-key-prefix",()->PREFIX+"grant:");
        r.add("execution.grant-execution-prefix",()->PREFIX+"reverse:");r.add("execution.recovery.enabled",()->false);
    }
    @BeforeAll static void guard(@Autowired HikariDataSource source,@Autowired JdbcTemplate jdbc,@Autowired StringRedisTemplate redis,@Autowired AgentExecutionMapper mapper) {
        verifyTarget(source,jdbc,redis);
        assertThat(mapper.sourceColumnPresent()).as("必须先经独立授权应用V002；测试绝不执行迁移").isEqualTo(1);
    }
    static void verifyTarget(HikariDataSource source,JdbcTemplate jdbc,StringRedisTemplate redis) {
        verifyDatabaseTarget(source,jdbc);verifyRedisTarget(redis);
    }
    static void verifyDatabaseTarget(HikariDataSource source,JdbcTemplate jdbc) {
        assertThat(source.getJdbcUrl()).startsWith(IntegrationEndpoint.url(IntegrationEndpoint.RC));assertThat(source.getUsername()).isEqualTo(IntegrationEndpoint.RC_USER);
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo(IntegrationEndpoint.RC);
        assertThat(jdbc.queryForObject("SELECT @@session.time_zone",String.class)).isEqualTo("+00:00");
    }
    static void verifyRedisTarget(StringRedisTemplate redis) {
        var factory=(LettuceConnectionFactory)redis.getConnectionFactory();assertThat(factory.getDatabase()).isEqualTo(15);
        assertThat(factory.getHostName()).isEqualTo(IntegrationEndpoint.LOOPBACK);assertThat(factory.getPort()).isEqualTo(IntegrationEndpoint.REDIS_PORT);
    }
    @BeforeEach void fixtures() {
        verifyTarget(dataSource,jdbc,redis);baseline=counts();baselineKeys=redisSize();name="ea"+UUID.randomUUID().toString().replace("-","").substring(0,20);
        merchant=insert("INSERT INTO merchant (merchant_code,name) VALUES (?,?)",name,"执行测试");
        user=insert("INSERT INTO sys_user (merchant_id,username,password_hash,display_name) VALUES (?,?,?,?)",merchant,name,encoder.encode("execution-test-only"),"执行测试");
        conversation=createConversation();var dbUser=users.findById(user);session=sessions.create(dbUser,clock.instant());
        identity=ExecutionIdentity.from(authentication.authenticate(session.token()),sessions.readIdentity(session.token()));
    }
    @AfterEach void cleanup() {
        String ids="merchant="+merchant+", user="+user+", conversations="+ownedConversations+", executions="+ownedExecutions+", name="+name+", namespace="+PREFIX;
        if(!resources.canClean(ids))return;
        boolean databaseReady=resources.attempt("确认数据库目标；"+ids,()->verifyDatabaseTarget(dataSource,jdbc));
        boolean redisReady=resources.attempt("确认 Redis 目标；"+ids,()->verifyRedisTarget(redis));
        for(var actor:ownedActors)actor.cleanup(databaseReady,redisReady);
        for(long c:ownedConversations) {
            var executions=new LinkedHashSet<Long>();
            ownedExecutions.forEach((e,owner)->{if(owner==c)executions.add(e);});
            if(databaseReady)resources.attempt("读取本轮执行 ID；"+ids,()->executions.addAll(jdbc.queryForList("SELECT id FROM agent_execution WHERE merchant_id=? AND user_id=? AND conversation_id=?",Long.class,merchant,user,c)));
            for(long e:executions) {
                if(redisReady)resources.attempt("撤销 Grant execution="+e+"；"+ids,()->grants.revoke(merchant,user,c,e));
                if(databaseReady) {
                    resources.attempt("清理消息 execution="+e+"；"+ids,()->jdbc.update("DELETE FROM chat_message WHERE merchant_id=? AND conversation_id=? AND execution_id=?",merchant,c,e));
                    resources.attempt("清理执行 execution="+e+"；"+ids,()->jdbc.update("DELETE FROM agent_execution WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?",e,merchant,user,c));
                }
            }
            if(databaseReady)resources.attempt("清理会话 "+c+"；"+ids,()->jdbc.update("DELETE FROM conversation WHERE id=? AND merchant_id=? AND user_id=?",c,merchant,user));
        }
        if(redisReady&&session!=null)resources.attempt("撤销登录态；"+ids,()->sessions.logout(session.token()));
        if(databaseReady) {
            if(user>0)resources.attempt("清理用户；"+ids,()->jdbc.update("DELETE FROM sys_user WHERE id=? AND merchant_id=? AND username=?",user,merchant,name));
            if(merchant>0)resources.attempt("清理商家；"+ids,()->jdbc.update("DELETE FROM merchant WHERE id=? AND merchant_code=?",merchant,name));
            if(baseline!=null)resources.attempt("检查数据库残留；"+ids,()->assertThat(counts()).isEqualTo(baseline));
        }
        if(redisReady) {
            if(baselineKeys!=null)resources.attempt("检查 Redis 键数；"+ids,()->assertThat(redisSize()).isEqualTo(baselineKeys));
            resources.attempt("检查 Redis 命名空间；"+ids,()->{try(var keys=redis.scan(ScanOptions.scanOptions().match(PREFIX+"*").count(100).build())){assertThat(keys.hasNext()).isFalse();}});
        }
    }
    long createConversation(){long c=insert("INSERT INTO conversation (merchant_id,user_id) VALUES (?,?)",merchant,user);ownedConversations.add(c);return c;}
    AgentExecutionService.StartResult start(String key,String content){var run=service.start(identity,new StartExecutionCommand(conversation,key,content));ownedExecutions.put(run.execution().getId(),conversation);return run;}
    AgentExecutionService.StartResult startIn(long target,String key,String content){var run=service.start(identity,new StartExecutionCommand(target,key,content));ownedExecutions.put(run.execution().getId(),target);return run;}
    TestActor createActor(boolean otherMerchant) {
        // 先登记再逐步初始化，初始化失败也只清理已知的本轮 ID。
        var actor=new TestActor();ownedActors.add(actor);actor.ownsMerchant=otherMerchant;
        actor.merchantId=otherMerchant?insert("INSERT INTO merchant (merchant_code,name) VALUES (?,?)",actor.name,"隔离测试"):merchant;
        actor.userId=insert("INSERT INTO sys_user (merchant_id,username,password_hash,display_name) VALUES (?,?,?,?)",actor.merchantId,actor.name,encoder.encode("execution-test-only"),"隔离测试");
        actor.conversationId=insert("INSERT INTO conversation (merchant_id,user_id) VALUES (?,?)",actor.merchantId,actor.userId);
        actor.session=sessions.create(users.findById(actor.userId),clock.instant());
        actor.identity=ExecutionIdentity.from(authentication.authenticate(actor.session.token()),sessions.readIdentity(actor.session.token()));return actor;
    }
    class TestActor {
        final String name="ea"+UUID.randomUUID().toString().replace("-","").substring(0,20);
        long merchantId,userId,conversationId;boolean ownsMerchant;
        LoginSessionService.CreatedSession session;ExecutionIdentity identity;
        AgentExecutionService.StartResult start(String key,String content){return service.start(identity,new StartExecutionCommand(conversationId,key,content));}
        void cleanup(boolean databaseReady,boolean redisReady) {
            String ids="actor merchant="+merchantId+", user="+userId+", conversation="+conversationId;
            var executions=new ArrayList<Long>();
            if(databaseReady&&conversationId>0)resources.attempt("读取本轮执行；"+ids,()->executions.addAll(jdbc.queryForList("SELECT id FROM agent_execution WHERE merchant_id=? AND user_id=? AND conversation_id=?",Long.class,merchantId,userId,conversationId)));
            for(long id:executions) {
                if(redisReady)resources.attempt("撤销本轮 Grant；"+ids,()->grants.revoke(merchantId,userId,conversationId,id));
                if(databaseReady) {
                    resources.attempt("清理本轮消息；"+ids,()->jdbc.update("DELETE FROM chat_message WHERE merchant_id=? AND conversation_id=? AND execution_id=?",merchantId,conversationId,id));
                    resources.attempt("清理本轮执行；"+ids,()->jdbc.update("DELETE FROM agent_execution WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?",id,merchantId,userId,conversationId));
                }
            }
            if(redisReady&&session!=null)resources.attempt("撤销本轮登录态；"+ids,()->sessions.logout(session.token()));
            if(databaseReady) {
                if(conversationId>0)resources.attempt("清理本轮会话；"+ids,()->jdbc.update("DELETE FROM conversation WHERE id=? AND merchant_id=? AND user_id=?",conversationId,merchantId,userId));
                if(userId>0)resources.attempt("清理本轮用户；"+ids,()->jdbc.update("DELETE FROM sys_user WHERE id=? AND merchant_id=? AND username=?",userId,merchantId,name));
                if(ownsMerchant&&merchantId>0)resources.attempt("清理本轮商家；"+ids,()->jdbc.update("DELETE FROM merchant WHERE id=? AND merchant_code=?",merchantId,name));
            }
        }
    }
    void finishFailed(long id){service.finish(identity,new FinishExecutionCommand(conversation,id,"FAILED",null,null,null,null,null,null,null,null,"MODEL_CALL_FAILED",null));}
    void expire(long id,String source){Instant now=clock.instant();jdbc.update("UPDATE agent_execution SET started_at=?,deadline_at=?,execution_source=? WHERE id=? AND merchant_id=? AND user_id=?",utc(now.minusSeconds(300)),utc(now.minusSeconds(1)),source,id,merchant,user);}
    AgentExecutionMapper.Candidate candidate(long id) {
        var row = executionMapper.findOwned(merchant, user, conversation, id);
        return new AgentExecutionMapper.Candidate(id, merchant, user, conversation, row.getDeadlineAt());
    }
    static LocalDateTime utc(Instant value){return LocalDateTime.ofInstant(value,ZoneOffset.UTC);}
    long insert(String sql,Object... values){var keys=new GeneratedKeyHolder();jdbc.update(c->{var p=c.prepareStatement(sql,Statement.RETURN_GENERATED_KEYS);for(int i=0;i<values.length;i++)p.setObject(i+1,values[i]);return p;},keys);return Objects.requireNonNull(keys.getKey()).longValue();}
    Map<String,Long> counts(){var result=new TreeMap<String,Long>();for(String table:TABLES)result.put(table,jdbc.queryForObject("SELECT COUNT(*) FROM `"+table+"`",Long.class));return result;}
    Long redisSize(){try(var connection=redis.getConnectionFactory().getConnection()){return connection.serverCommands().dbSize();}}
    static void expect(Runnable operation,ErrorCode code){assertThatThrownBy(operation::run).isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(code));}
}
