package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.AgentStreamRequest;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentStreamRequestFactory;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

/** 仅在专用测试库执行；继承目标、UTC、Redis DB 15 校验及精确夹具清理。 */
@SpringBootTest(properties = {"execution.service.incoming-key=request-test-in", "execution.service.outgoing-key=request-test-out"})
class ExecutionRequestAssemblyIT extends ExecutionFixture {
    @Autowired AgentStreamRequestFactory factory;
    @Autowired SqlSessionFactory sqlSessions;

    @BeforeAll static void exactSchemaBeforeAnyFixture(@Autowired JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'",Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()",Integer.class)).isEqualTo(123);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_execution'",Integer.class)).isEqualTo(23);
    }

    @ParameterizedTest
    @ValueSource(strings={"SUCCEEDED","PARTIAL","FAILED","INTERRUPTED","RUNNING","missing-user","missing-assistant","partial-assistant"})
    void selectsOnlyActualCompleteSucceededDatabaseRounds(String kind) {
        String status=List.of("PARTIAL","FAILED","INTERRUPTED","RUNNING").contains(kind)?kind:"SUCCEEDED";
        long old=seed(status,kind.equals("missing-user")?null:"旧问题",kind.equals("missing-assistant")?null:"旧回答",
                kind.equals("partial-assistant")?"PARTIAL":"COMPLETE",1,null);
        long current=current("本次问题",100);
        var history=factory.create(identity,scope(current)).request().history();
        if(kind.equals("SUCCEEDED")) {
            assertThat(history).extracting(AgentStreamRequest.HistoryMessage::content).containsExactly("旧问题","旧回答");
            // 历史来源仍为 NULL，不因装配请求而改写或排除合格旧历史。
            assertThat(executionMapper.findOwned(merchant,user,conversation,old).getExecutionSource()).isNull();
        } else assertThat(history).isEmpty();
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void isolatesOtherUserAndMerchantUsingRealJoins(boolean otherMerchant) {
        seed("SUCCEEDED","本商家问题","本商家回答","COMPLETE",1,null);
        var actor=createActor(otherMerchant);
        seedFor(actor.merchantId,actor.userId,actor.conversationId,"SUCCEEDED","隔离问题","隔离回答","COMPLETE",1,null);
        long current=current("本次问题",100);
        assertThat(factory.create(identity,scope(current)).request().history()).extracting(AgentStreamRequest.HistoryMessage::content)
                .containsExactly("本商家问题","本商家回答");
        assertThat(messageMapper.findHistoryRounds(merchant,actor.userId,conversation,current,100L,32768,10)).isEmpty();
        expect(()->factory.create(actor.identity,scope(current)),ErrorCode.RESOURCE_NOT_FOUND);
    }

    @ParameterizedTest @ValueSource(ints={32768,32769})
    void filtersWholeOversizedRoundsInMysqlByUtf8Bytes(int bytes) {
        String text="中".repeat(10922)+"a".repeat(bytes-32766);
        long old=seed("SUCCEEDED",text,"回答","COMPLETE",1,null);
        long current=current("本次问题",100);
        assertThat(jdbc.queryForObject("SELECT OCTET_LENGTH(content) FROM chat_message WHERE execution_id=? AND role='USER'",Integer.class,old)).isEqualTo(bytes);
        var rounds=messageMapper.findHistoryRounds(merchant,user,conversation,current,100L,32768,10);
        if(bytes==32768) {
            assertThat(rounds).hasSize(1);assertThat(rounds.get(0).userContent()).isEqualTo(text);
        } else assertThat(rounds).isEmpty();
    }

    @Test void stopsAt128KiBAndNeverSplitsACompleteRound() {
        seed("SUCCEEDED","旧","旧","COMPLETE",1,null);
        String text="😀".repeat(8192);
        seed("SUCCEEDED",text,text,"COMPLETE",3,null);
        seed("SUCCEEDED",text,text,"COMPLETE",5,null);
        long current=current("本次问题",100);
        assertThat(factory.create(identity,scope(current)).request().history()).extracting(AgentStreamRequest.HistoryMessage::content)
                .containsExactly(text,text,text,text);
    }

    @Test void limitsTenNewestPairsAndExcludesCurrentAndFutureMessages() {
        for(int i=1;i<=12;i++)seed("SUCCEEDED","u"+i,"a"+i,"COMPLETE",2L*i-1,null);
        long current=current("本次问题",100);
        seed("SUCCEEDED","未来问题","未来回答","COMPLETE",102,null);
        var history=factory.create(identity,scope(current)).request().history();
        assertThat(history).hasSize(20);
        assertThat(history).extracting(AgentStreamRequest.HistoryMessage::content).containsExactlyElementsOf(
                IntStream.rangeClosed(3,12).boxed().flatMap(i->List.of("u"+i,"a"+i).stream()).toList());
        jdbc.update("UPDATE agent_execution SET status='SUCCEEDED',finished_at=? WHERE id=? AND merchant_id=? AND user_id=?",utc(clock.instant()),current,merchant,user);
        messageMapper.insert(new ChatMessage(null,merchant,conversation,current,101L,"ASSISTANT","本次回答","COMPLETE",null,null,null));
        assertThat(messageMapper.findHistoryRounds(merchant,user,conversation,current,200L,32768,20))
                .extracting(ChatMessageMapper.HistoryRound::executionId).doesNotContain(current);
    }

    @Test void assemblyIsReadOnlyAndBoundToTheActualPersistedUser() {
        long current=current("  中文😀 e\u0301\n",100);
        var before=counts();long keys=redisSize();
        long sequence=jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=?",Long.class,conversation);
        var prepared=factory.create(identity,scope(current));
        assertThat(prepared.request().question()).isEqualTo("  中文😀 e\u0301\n");
        assertThat(prepared.requestId()).isEqualTo(executionMapper.findOwned(merchant,user,conversation,current).getRequestId());
        assertThat(json.readTree(prepared.body()).size()).isEqualTo(8);
        assertThat(counts()).isEqualTo(before);assertThat(redisSize()).isEqualTo(keys);
        assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=?",Long.class,conversation)).isEqualTo(sequence);
        var wrong=new AgentFinishService.ExecutionScope(conversation,current,"11111111-1111-1111-1111-111111111111");
        expect(()->factory.create(identity,wrong),ErrorCode.EXECUTION_SCOPE_DENIED);
    }

    @Test void oversizedStartCreatesNoDatabaseRowsOrGrantAndLegacyQuestionIsNotTruncated() {
        var before=counts();long keys=redisSize();
        expect(()->service.start(identity,new StartExecutionCommand(conversation,"oversized","x".repeat(16385))),ErrorCode.PARAM_INVALID);
        assertThat(counts()).isEqualTo(before);assertThat(redisSize()).isEqualTo(keys);
        long current=current("x".repeat(16385),100);
        var original=messageMapper.findRole(merchant,conversation,current,"USER");
        before=counts();
        expect(()->factory.create(identity,scope(current)),ErrorCode.PARAM_INVALID);
        assertThat(messageMapper.findRole(merchant,conversation,current,"USER")).isEqualTo(original);
        assertThat(counts()).isEqualTo(before);assertThat(redisSize()).isEqualTo(keys);
    }

    @Test void explainsTheActualBoundHistoryQueryWithoutChangingSchema() {
        seed("SUCCEEDED","q","a","COMPLETE",1,null);
        long current=current("本次问题",100);
        var parameters=Map.of("merchantId",merchant,"userId",user,"conversationId",conversation,"executionId",current,
                "beforeSeqNo",100L,"maxContentBytes",32768,"limit",10);
        var bound=sqlSessions.getConfiguration().getMappedStatement(ChatMessageMapper.class.getName()+".findHistoryRounds").getBoundSql(parameters);
        Object[] values=bound.getParameterMappings().stream().map(p->parameters.get(p.getProperty())).toArray();
        var plan=jdbc.queryForList("EXPLAIN "+bound.getSql(),values);
        assertThat(plan).isNotEmpty();
        for(var step:plan)System.out.println("History EXPLAIN: table="+step.get("table")+", type="+step.get("type")
                +", key="+step.get("key")+", rows="+step.get("rows")+", Extra="+step.get("Extra"));
        assertThat(messageMapper.findHistoryRounds(merchant,user,conversation,current,100L,32768,10)).hasSize(1);
    }

    long current(String text,long sequence) {return seed("RUNNING",text,null,"COMPLETE",sequence,"CHAT_API");}
    AgentFinishService.ExecutionScope scope(long id) {
        return new AgentFinishService.ExecutionScope(conversation,id,executionMapper.findOwned(merchant,user,conversation,id).getRequestId());
    }
    long seed(String status,String question,String answer,String messageStatus,long sequence,String source) {
        return seedFor(merchant,user,conversation,status,question,answer,messageStatus,sequence,source);
    }
    long seedFor(long merchantId,long userId,long conversationId,String status,String question,String answer,String messageStatus,long sequence,String source) {
        var now=clock.instant();
        long id=insert("INSERT INTO agent_execution (merchant_id,user_id,conversation_id,client_request_id,request_id,status,started_at,deadline_at,finished_at,execution_source) VALUES (?,?,?,?,?,?,?,?,?,?)",
                merchantId,userId,conversationId,UUID.randomUUID().toString(),UUID.randomUUID().toString(),status,utc(now),utc(now.plusSeconds(180)),status.equals("RUNNING")?null:utc(now),source);
        ownedExecutions.put(id,conversationId);
        if(question!=null)messageMapper.insert(new ChatMessage(null,merchantId,conversationId,id,sequence,"USER",question,"COMPLETE",null,null,null));
        if(answer!=null)messageMapper.insert(new ChatMessage(null,merchantId,conversationId,id,sequence+1,"ASSISTANT",answer,messageStatus,null,null,null));
        jdbc.update("UPDATE conversation SET next_message_seq=GREATEST(next_message_seq,?) WHERE id=? AND merchant_id=? AND user_id=?",sequence+2,conversationId,merchantId,userId);
        return id;
    }
}
