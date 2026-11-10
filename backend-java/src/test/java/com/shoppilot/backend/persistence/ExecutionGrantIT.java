package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.ExecutionGrantService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

class ExecutionGrantIT extends ExecutionFixture {
    @Test void realLuaCreatesDigestAnd210SecondKeysWithoutRenewing() {
        var run=start("ttl","问题");String digest=ExecutionGrantService.digest(run.grant().raw());String key=PREFIX+"grant:"+digest;
        assertThat(Base64.getUrlDecoder().decode(run.grant().raw())).hasSize(32);assertThat(digest).hasSize(64);
        assertThat(run.execution().getDeadlineAt()).isEqualTo(run.execution().getStartedAt().plusSeconds(180));
        assertThat(redis.opsForValue().get(key)).doesNotContain(run.grant().raw());
        assertThat(redis.opsForValue().get(PREFIX+"reverse:"+run.execution().getId())).isEqualTo(digest);
        assertThat(redis.getExpire(key,java.util.concurrent.TimeUnit.MILLISECONDS)).isBetween(1L,210000L);
        assertThat(redis.getExpire(PREFIX+"reverse:"+run.execution().getId(),java.util.concurrent.TimeUnit.MILLISECONDS)).isBetween(1L,210000L);
        redis.expire(key,Duration.ofSeconds(120));Long before=redis.getExpire(key,java.util.concurrent.TimeUnit.MILLISECONDS);
        Long beforeReverse=redis.getExpire(PREFIX+"reverse:"+run.execution().getId(),java.util.concurrent.TimeUnit.MILLISECONDS);
        grants.verify(run.grant().raw(),merchant,user,conversation,run.execution().getId(),run.execution().getRequestId(),"sales.read");
        assertThat(redis.getExpire(key,java.util.concurrent.TimeUnit.MILLISECONDS)).isBetween(1L,before);
        assertThat(redis.getExpire(PREFIX+"reverse:"+run.execution().getId(),java.util.concurrent.TimeUnit.MILLISECONDS)).isBetween(1L,beforeReverse);
    }
    @Test void logoutInvalidatesGrantWhileAnotherDeviceRemainsActive() {
        var run=start("logout","问题");var other=sessions.create(users.findById(user),clock.instant());
        try{sessions.logout(session.token());expect(()->grants.verify(run.grant().raw(),merchant,user,conversation,run.execution().getId(),run.execution().getRequestId(),"context.read"),ErrorCode.EXECUTION_GRANT_INVALID);
            assertThat(authentication.authenticate(other.token()).user().id()).isEqualTo(Long.toString(user));
        }finally{resources.attempt("撤销本轮第二登录态",()->sessions.logout(other.token()));}
    }
    @Test void finalStateRevokesBothKeysAndCannotBeUsedForTools() {
        var run=start("finish","问题");finishFailed(run.execution().getId());
        assertThat(redis.opsForValue().get(PREFIX+"reverse:"+run.execution().getId())).isNull();
        expect(()->grants.verify(run.grant().raw(),merchant,user,conversation,run.execution().getId(),run.execution().getRequestId(),"refunds.read"),ErrorCode.EXECUTION_GRANT_INVALID);
    }
    @Test void changedDatabaseDeadlineAndWrongScopeNeverPass() {
        var run=start("scope","问题");
        expect(()->grants.verify(run.grant().raw(),merchant+1,user,conversation,run.execution().getId(),run.execution().getRequestId(),"sales.read"),ErrorCode.EXECUTION_SCOPE_DENIED);
        expire(run.execution().getId(),"CHAT_API");
        expect(()->grants.verify(run.grant().raw(),merchant,user,conversation,run.execution().getId(),run.execution().getRequestId(),"sales.read"),ErrorCode.EXECUTION_GRANT_INVALID);
    }

    @ParameterizedTest @ValueSource(strings={"MERCHANT","USER","CONVERSATION","EXECUTION","REQUEST","ACTION"})
    void scopeMismatchPreservesBothRealKeysAndValidUse(String field) {
        var run=start("bound-grant","问题");var other=startIn(createConversation(),"bound-grant","其他问题");
        String value=redis.opsForValue().get(key(run)),otherValue=redis.opsForValue().get(key(other));
        expect(()->grants.verify(run.grant().raw(),field.equals("MERCHANT")?merchant+1:merchant,field.equals("USER")?user+1:user,
                field.equals("CONVERSATION")?other.execution().getConversationId():conversation,
                field.equals("EXECUTION")?other.execution().getId():run.execution().getId(),
                field.equals("REQUEST")?UUID.randomUUID().toString():run.execution().getRequestId(),field.equals("ACTION")?"sql.execute":"sales.read"),ErrorCode.EXECUTION_SCOPE_DENIED);
        assertThat(redis.opsForValue().get(key(run))).isEqualTo(value);assertThat(redis.opsForValue().get(key(other))).isEqualTo(otherValue);
        assertValid(grants,run);assertValid(grants,other);
    }

    @ParameterizedTest @ValueSource(longs={-1,0,1})
    void javaDeadlineRejectsAtBoundaryWhileRealKeysRemain(long offset) {
        var run=start("unchanged-deadline","问题");var deadline=run.execution().getDeadlineAt();
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",run.execution().getId(),merchant);
        var controlled=grantService(redis,Clock.fixed(deadline.plusMillis(offset),ZoneOffset.UTC));
        if(offset<0)assertValid(controlled,run);else expect(()->assertValid(controlled,run),ErrorCode.EXECUTION_GRANT_INVALID);
        assertThat(redis.getExpire(key(run),java.util.concurrent.TimeUnit.MILLISECONDS)).isBetween(1L,210000L);
        assertThat(redis.hasKey(PREFIX+"reverse:"+run.execution().getId())).isTrue();
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",run.execution().getId(),merchant)).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(strings={"USER","MERCHANT"})
    void disabledCurrentIdentityCannotUseItsGrant(String target) {
        var run=start("disabled-identity","问题");
        if(target.equals("USER"))jdbc.update("UPDATE sys_user SET status='DISABLED' WHERE id=? AND merchant_id=?",user,merchant);
        else jdbc.update("UPDATE merchant SET status='DISABLED' WHERE id=?",merchant);
        expect(()->assertValid(grants,run),ErrorCode.ACCOUNT_DISABLED);
        assertThat(redis.hasKey(key(run))).isTrue();
    }

    @Test void preciseRepeatedRevocationPreservesOtherExecution() {
        var run=start("revoke-one","问题");var other=startIn(createConversation(),"revoke-one","其他问题");
        var otherValue=redis.opsForValue().get(key(other));
        grants.revoke(merchant,user,conversation,run.execution().getId());grants.revoke(merchant,user,conversation,run.execution().getId());
        assertThat(redis.hasKey(key(run))).isFalse();assertThat(redis.hasKey(PREFIX+"reverse:"+run.execution().getId())).isFalse();
        assertThat(redis.opsForValue().get(key(other))).isEqualTo(otherValue);assertValid(grants,other);
        expect(()->assertValid(grants,run),ErrorCode.EXECUTION_GRANT_INVALID);
    }

    @Test void wrongReverseDigestCannotDeleteAnotherGrant() {
        var run=start("wrong-digest","问题");var other=startIn(createConversation(),"wrong-digest","其他问题");
        String reverse=PREFIX+"reverse:"+run.execution().getId(),digest=ExecutionGrantService.digest(run.grant().raw());
        var value=redis.opsForValue().get(key(run));var otherValue=redis.opsForValue().get(key(other));
        try {
            redis.opsForValue().set(reverse,ExecutionGrantService.digest(other.grant().raw()),Duration.ofMillis(redis.getExpire(key(run),java.util.concurrent.TimeUnit.MILLISECONDS)));
            expect(()->grants.revoke(merchant,user,conversation,run.execution().getId()),ErrorCode.EXECUTION_SCOPE_DENIED);
            assertThat(redis.opsForValue().get(key(run))).isEqualTo(value);assertThat(redis.opsForValue().get(key(other))).isEqualTo(otherValue);
            assertValid(grants,other);
        } finally {
            resources.attempt("恢复本轮反向摘要，不延长正向键 TTL",()->redis.opsForValue().set(reverse,digest,Duration.ofMillis(redis.getExpire(key(run),java.util.concurrent.TimeUnit.MILLISECONDS))));
        }
        assertValid(grants,run);
    }

    @Test void duplicateIssueDoesNotOverwriteReverseIndex() {
        var run=start("issue-collision","问题");var value=redis.opsForValue().get(key(run));
        expect(()->grants.issue(identity,run.execution()),ErrorCode.AUTH_STATE_UNAVAILABLE);
        assertThat(redis.opsForValue().get(key(run))).isEqualTo(value);
        assertThat(redis.opsForValue().get(PREFIX+"reverse:"+run.execution().getId())).isEqualTo(ExecutionGrantService.digest(run.grant().raw()));
        assertValid(grants,run);
    }

    @Test void clientIssueFailureNeverCreatesGrantOrChangesExecution() {
        var run=start("issue-fault","问题");var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?",run.execution().getId());var size=redisSize();
        var client=mock(StringRedisTemplate.class,delegatesTo(redis));
        doThrow(new RedisConnectionFailureException("测试客户端故障")).when(client).execute(any(RedisScript.class),anyList(),anyString(),anyString(),anyString());
        expect(()->grantService(client,clock).issue(identity,run.execution()),ErrorCode.AUTH_STATE_UNAVAILABLE);
        assertThat(redisSize()).isEqualTo(size);assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?",run.execution().getId())).isEqualTo(before);assertValid(grants,run);
    }

    @Test void clientIssueResponseLossCompensatesRealLuaKeys() {
        var run=start("issue-response-loss","问题");grants.revoke(merchant,user,conversation,run.execution().getId());
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?",run.execution().getId());var size=redisSize();
        var client=mock(StringRedisTemplate.class,delegatesTo(redis));
        doAnswer(call->{
            Long result=redis.execute(call.getArgument(0),call.getArgument(1),new Object[]{call.getArgument(2),call.getArgument(3),call.getArgument(4)});
            assertThat(result).isEqualTo(1L);throw new RedisConnectionFailureException("测试客户端丢失签发响应");
        }).when(client).execute(any(RedisScript.class),anyList(),anyString(),anyString(),anyString());
        expect(()->grantService(client,clock).issue(identity,run.execution()),ErrorCode.AUTH_STATE_UNAVAILABLE);
        assertThat(redisSize()).isEqualTo(size);assertThat(redis.hasKey(PREFIX+"reverse:"+run.execution().getId())).isFalse();
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?",run.execution().getId())).isEqualTo(before);
        expect(()->assertValid(grants,run),ErrorCode.EXECUTION_GRANT_INVALID);
    }

    @Test void clientVerificationFailureFailsClosedWithoutLeakingGrant() {
        var run=start("verify-fault","问题");var client=mock(StringRedisTemplate.class,delegatesTo(redis));
        doThrow(new RedisConnectionFailureException("测试客户端故障")).when(client).execute(any(RedisScript.class),anyList(),anyString(),anyString(),anyString());
        assertThatThrownBy(()->assertValid(grantService(client,clock),run)).isInstanceOfSatisfying(BusinessException.class,error->{
            assertThat(error.getErrorCode()).isEqualTo(ErrorCode.AUTH_STATE_UNAVAILABLE);assertThat(error.toString()).doesNotContain(run.grant().raw());
        });
        assertValid(grants,run);
    }

    @Test void clientRevokeFailureKeepsCommittedTerminalAndCannotAuthorize() {
        var run=start("revoke-fault","问题");var client=mock(StringRedisTemplate.class,delegatesTo(redis));
        doThrow(new RedisConnectionFailureException("测试客户端故障")).when(client).execute(any(RedisScript.class),anyList(),anyString(),anyString());
        var finishing=new AgentExecutionService(conversations,executionMapper,messageMapper,authentication,grantService(client,clock),clock,json,manager);
        var result=finishing.finish(identity,new FinishExecutionCommand(conversation,run.execution().getId(),"SUCCEEDED","答复","COMPLETE",null,null,null,null,null,null,null,null));
        assertThat(result.grantRevoked()).isFalse();assertThat(result.execution().getStatus()).isEqualTo("SUCCEEDED");assertThat(redis.hasKey(key(run))).isTrue();
        expect(()->assertValid(grants,run),ErrorCode.EXECUTION_GRANT_INVALID);
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?",run.execution().getId());
        finishing.finish(identity,new FinishExecutionCommand(conversation,run.execution().getId(),"FAILED",null,null,null,null,null,null,null,null,"MODEL_CALL_FAILED",null));
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?",run.execution().getId())).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT'",Long.class,run.execution().getId())).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=?",Long.class,conversation)).isEqualTo(3L);
    }

    private String key(AgentExecutionService.StartResult run){return PREFIX+"grant:"+ExecutionGrantService.digest(run.grant().raw());}
    private void assertValid(ExecutionGrantService instance,AgentExecutionService.StartResult run) {
        var row=run.execution();
        assertThat(instance.verify(run.grant().raw(),merchant,user,row.getConversationId(),row.getId(),row.getRequestId(),"sales.read").executionId()).isEqualTo(row.getId());
    }
    private ExecutionGrantService grantService(StringRedisTemplate client,Clock source) {
        return new ExecutionGrantService(client,json,new SecureRandom(),source,authentication,executionMapper,PREFIX+"grant:",PREFIX+"reverse:",PREFIX+"login:");
    }
}
