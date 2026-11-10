package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.*;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.shoppilot.backend.service.AgentExecutionServiceTests.*;

class ExecutionGrantServiceTests {
    private final StringRedisTemplate redis=mock(StringRedisTemplate.class);
    private final ValueOperations<String,String> values=mock(ValueOperations.class);
    private final LoginAuthenticationService auth=mock(LoginAuthenticationService.class);
    private final AgentExecutionMapper mapper=mock(AgentExecutionMapper.class);
    private final JsonMapper json=JsonMapper.builder().build();
    private final Map<String,String> data=new HashMap<>();
    private final Map<String,Long> ttls=new HashMap<>();
    private final ExecutionGrantService grants=new ExecutionGrantService(redis,json,new SecureRandom(),Clock.fixed(NOW,ZoneOffset.UTC),auth,mapper,"grant:","reverse:","login:");

    @BeforeEach void setup() {
        when(redis.opsForValue()).thenReturn(values);when(values.get(anyString())).thenAnswer(c->data.get(c.getArgument(0)));
        data.put(identity().session().key(),identity().session().value());ttls.put(identity().session().key(),500000L);
        when(auth.authenticateSession(any())).thenReturn(principal());when(mapper.findOwned(1L,101L,701L,801L)).thenReturn(row());
        doAnswer(c->{
            RedisScript<Long> script=c.getArgument(0);List<String> keys=c.getArgument(1);
            String first=c.getArgument(2),second=c.getArgument(3),third=c.getArgument(4);
            if(script.getScriptAsString().contains("redis.call('SET'")) {
                if(!Objects.equals(data.get(keys.get(2)),first)||ttls.getOrDefault(keys.get(2),-2L)<=0)return -1L;
                if(data.containsKey(keys.get(0))||data.containsKey(keys.get(1)))return 0L;
                data.put(keys.get(0),second);data.put(keys.get(1),third);ttls.put(keys.get(0),210000L);ttls.put(keys.get(1),210000L);return 1L;
            }
            return Objects.equals(data.get(keys.get(0)),first)&&Objects.equals(data.get(keys.get(1)),second)
                    &&Objects.equals(data.get(keys.get(2)),third)&&keys.stream().allMatch(k->ttls.getOrDefault(k,-2L)>0)?1L:0L;
        }).when(redis).execute(any(RedisScript.class),anyList(),anyString(),anyString(),anyString());
        doAnswer(c->{List<String> keys=c.getArgument(1);String digest=c.getArgument(2),expected=c.getArgument(3);
            if(!Objects.equals(data.get(keys.get(1)),digest))return 0L;
            if(data.get(keys.get(0))!=null&&!Objects.equals(data.get(keys.get(0)),expected))return 0L;
            keys.forEach(data::remove);return 1L;
        }).when(redis).execute(any(RedisScript.class),anyList(),anyString(),anyString());
    }
    @Test void generates32BytesAndOnlyStoresDigestWithFixedTtl() {
        var issued=grants.issue(identity(),row());String digest=ExecutionGrantService.digest(issued.raw());
        assertThat(Base64.getUrlDecoder().decode(issued.raw())).hasSize(32);assertThat(digest).hasSize(64);
        assertThat(data.get("reverse:801")).isEqualTo(digest);assertThat(data.get("grant:"+digest)).doesNotContain(issued.raw());
        assertThat(data.get("grant:"+digest)).contains("\"purpose\":\"CHAT\"","\"expiresAt\":\"2026-11-09T02:03:35.123Z\"");
        assertThat(ttls.get("grant:"+digest)).isEqualTo(210000L);assertThat(ttls.get("reverse:801")).isEqualTo(210000L);
        assertThat(issued.toString()).doesNotContain(issued.raw());assertThat(json.writeValueAsString(issued)).doesNotContain(issued.raw());
        verify(redis,never()).scan(any());
    }
    @Test void validGrantChecksDatabaseAndDoesNotRenewTtl() {
        var issued=grants.issue(identity(),row());String key="grant:"+ExecutionGrantService.digest(issued.raw());ttls.put(key,100000L);
        var context=verifyGrant(issued.raw(),1L,101L,701L,801L,row().getRequestId(),"sales.read");
        assertThat(context.identity().merchantId()).isEqualTo(1L);assertThat(ttls.get(key)).isEqualTo(100000L);
        verify(mapper,times(2)).findOwned(1L,101L,701L,801L);
    }
    @ParameterizedTest @ValueSource(strings={"merchant","user","conversation","execution","request","action"})
    void mismatchedBindingsAreDenied(String field) {
        var grant=grants.issue(identity(),row());
        expect(()->verifyGrant(grant.raw(),field.equals("merchant")?2L:1L,field.equals("user")?102L:101L,
                field.equals("conversation")?702L:701L,field.equals("execution")?802L:801L,
                field.equals("request")?UUID.randomUUID().toString():row().getRequestId(),field.equals("action")?"sql.execute":"sales.read"),ErrorCode.EXECUTION_SCOPE_DENIED);
    }
    @ParameterizedTest @ValueSource(strings={"login-removed","grant-expired","grant-removed","reverse-removed"})
    void missingExpiredOrRevokedStateFailsClosed(String failure) {
        var issued=grants.issue(identity(),row());String key="grant:"+ExecutionGrantService.digest(issued.raw());
        switch(failure){case "login-removed"->data.remove(identity().session().key());case "grant-expired"->ttls.put(key,0L);case "grant-removed"->data.remove(key);default->data.remove("reverse:801");}
        expect(()->verifyGrant(issued.raw(),1L,101L,701L,801L,row().getRequestId(),"context.read"),ErrorCode.EXECUTION_GRANT_INVALID);
    }
    @ParameterizedTest @ValueSource(strings={"NULL","chat_api","SUCCEEDED","EXPIRED"})
    void redisCannotOverrideDatabaseState(String failure) {
        var issued=grants.issue(identity(),row());var changed=row();
        if(failure.equals("NULL"))changed.setExecutionSource(null);else if(failure.equals("chat_api"))changed.setExecutionSource("chat_api");else if(failure.equals("SUCCEEDED"))changed.setStatus("SUCCEEDED");else changed.setDeadlineAt(NOW);
        when(mapper.findOwned(1L,101L,701L,801L)).thenReturn(changed);
        expect(()->verifyGrant(issued.raw(),1L,101L,701L,801L,row().getRequestId(),"refunds.read"),ErrorCode.EXECUTION_GRANT_INVALID);
    }
    @Test void revocationIsExactAndDoesNotTouchOtherKeys() {
        var issued=grants.issue(identity(),row());data.put("unrelated","retained");
        grants.revoke(1L,101L,701L,801L);grants.revoke(1L,101L,701L,801L);
        assertThat(data).containsEntry("unrelated","retained").containsKey(identity().session().key()).doesNotContainKey("reverse:801");
        assertThat(data).doesNotContainKey("grant:"+ExecutionGrantService.digest(issued.raw()));
    }
    @Test void uncertainIssueCompensatesOnlyItsOwnDigest() {
        doAnswer(c->{List<String> keys=c.getArgument(1);data.put(keys.get(0),c.getArgument(3));data.put(keys.get(1),c.getArgument(4));throw new RedisConnectionFailureException("模拟响应丢失");})
                .when(redis).execute(any(RedisScript.class),anyList(),anyString(),anyString(),anyString());
        expect(()->grants.issue(identity(),row()),ErrorCode.AUTH_STATE_UNAVAILABLE);
        assertThat(data.keySet()).containsExactly(identity().session().key());
    }
    @Test void unavailableRedisNeverBecomesInvalidUserOrSuccessfulGrant() {
        var issued=grants.issue(identity(),row());when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("模拟故障"));
        expect(()->verifyGrant(issued.raw(),1L,101L,701L,801L,row().getRequestId(),"context.read"),ErrorCode.AUTH_STATE_UNAVAILABLE);
    }
    @Test void revokedDuringDatabaseReadIsRejectedBySecondAtomicCheck() {
        var issued=grants.issue(identity(),row());when(mapper.findOwned(1L,101L,701L,801L)).thenAnswer(c->{data.remove(identity().session().key());return row();});
        expect(()->verifyGrant(issued.raw(),1L,101L,701L,801L,row().getRequestId(),"context.read"),ErrorCode.EXECUTION_GRANT_INVALID);
    }
    @Test void expiredGrantCanStillBePreciselyRevokedAfterDatabaseRecovery() {
        var issued=grants.issue(identity(),row());String key="grant:"+ExecutionGrantService.digest(issued.raw());
        data.put(key,data.get(key).replace("2026-11-09T02:03:00.123Z","2026-11-09T02:00:05.123Z"));
        grants.revoke(1L,101L,701L,801L);assertThat(data).doesNotContainKey(key).doesNotContainKey("reverse:801");
    }
    @Test void rejectsMalformedGrantAndCorruptStoredContextWithoutEchoingIt() {
        expect(()->verifyGrant("invalid",1L,101L,701L,801L,row().getRequestId(),"context.read"),ErrorCode.EXECUTION_GRANT_INVALID);
        var issued=grants.issue(identity(),row());String key="grant:"+ExecutionGrantService.digest(issued.raw());String valid=data.get(key);
        for(String invalid:new String[]{valid+" {}",valid.substring(0,valid.length()-1)+",\"debug_prompt\":\"private\"}"}) {
            data.put(key,invalid);
            expect(()->verifyGrant(issued.raw(),1L,101L,701L,801L,row().getRequestId(),"context.read"),ErrorCode.EXECUTION_GRANT_INVALID);
        }
    }
    private ExecutionGrantService.AuthorizedExecution verifyGrant(String raw,Long m,Long u,Long c,Long e,String request,String action){return grants.verify(raw,m,u,c,e,request,action);}
}
