package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;

class AgentStreamErrorReaderTests {
    static final String TRACE="22222222-2222-2222-2222-222222222222";
    final AgentStreamErrorReader reader=new AgentStreamErrorReader(JsonMapper.builder().build());

    static Stream<Arguments> pairs() {
        return Stream.of(Arguments.of(400,"PARAM_INVALID"),Arguments.of(401,"SERVICE_AUTH_FAILED"),
                Arguments.of(403,"EXECUTION_GRANT_INVALID"),Arguments.of(403,"EXECUTION_SCOPE_DENIED"),Arguments.of(403,"ACCOUNT_DISABLED"),
                Arguments.of(404,"RESOURCE_NOT_FOUND"),Arguments.of(405,"METHOD_NOT_ALLOWED"),Arguments.of(406,"NOT_ACCEPTABLE"),
                Arguments.of(409,"EXECUTION_ALREADY_RUNNING"),Arguments.of(413,"FILE_TOO_LARGE"),
                Arguments.of(415,"REQUEST_MEDIA_TYPE_UNSUPPORTED"),Arguments.of(429,"RATE_LIMITED"),
                Arguments.of(500,"INTERNAL_ERROR"),Arguments.of(502,"UPSTREAM_PROTOCOL_ERROR"),
                Arguments.of(503,"AUTH_STATE_UNAVAILABLE"),Arguments.of(503,"DATA_SERVICE_UNAVAILABLE"),Arguments.of(504,"AGENT_TIMEOUT"));
    }

    @ParameterizedTest @MethodSource("pairs")
    void preservesAllSeventeenIndependentlyDefinedPairs(int status,String code) {
        var rejected=reader.read(status,headers(),payload(code,"untrusted-message"));
        assertThat(rejected.httpStatus()).isEqualTo(status);assertThat(rejected.code()).isEqualTo(ErrorCode.valueOf(code));
        assertThat(rejected.requestId()).isEqualTo(TRACE);assertThat(rejected.toString()).doesNotContain("untrusted-message");
    }

    static Stream<Arguments> mismatches() {
        return pairs().flatMap(pair->{int valid=(int)pair.get()[0];String code=(String)pair.get()[1];
            return Stream.of(400,401,403,404,405,406,409,413,415,429,500,502,503,504).filter(status->status!=valid).map(status->Arguments.of(status,code));});
    }
    @ParameterizedTest @MethodSource("mismatches")
    void refusesEveryIncorrectHttpCodePair(int status,String code) {invalid(status,headers(),payload(code,"safe"));}

    @ParameterizedTest @ValueSource(ints={200,201,204,302,307,418,501,599})
    void refusesStatusesOutsideTheJ01ErrorSet(int status){invalid(status,headers(),payload("INTERNAL_ERROR","safe"));}

    @ParameterizedTest @ValueSource(strings={"code","message","data","timestamp","requestId"})
    void refusesMissingFieldsAndIncorrectTypes(String field) {
        var value=error("PARAM_INVALID","safe");value.remove(field);
        invalid(400,headers(),json(value));
        value=error("PARAM_INVALID","safe");value.put(field,Boolean.TRUE);
        invalid(400,headers(),json(value));
    }

    @ParameterizedTest @ValueSource(strings={"unknown-code","extra","duplicate","trailing","truncated","bad-time","wrong-id","request_id","data-array"})
    void rejectsUntrustedEnvelopeForms(String kind) {
        var value=error("PARAM_INVALID","safe");byte[] data;
        switch(kind){
            case "unknown-code"->value.put("code","UNKNOWN_BUSINESS_CODE");
            case "extra"->value.put("debug","sensitive");
            case "bad-time"->value.put("timestamp","2026-02-30T02:00:00.000Z");
            case "wrong-id"->value.put("requestId","33333333-3333-3333-3333-333333333333");
            case "request_id"->{value.remove("requestId");value.put("request_id",TRACE);}
            case "data-array"->value.put("data",List.of());
        }
        data=json(value);
        if(kind.equals("duplicate"))data=(new String(data,StandardCharsets.UTF_8).replace("\"code\":", "\"code\":\"PARAM_INVALID\",\"code\":")).getBytes(StandardCharsets.UTF_8);
        if(kind.equals("trailing"))data=(new String(data,StandardCharsets.UTF_8)+" {}").getBytes(StandardCharsets.UTF_8);
        if(kind.equals("truncated"))data=java.util.Arrays.copyOf(data,data.length-1);
        invalid(400,headers(),data);
    }

    @Test void rejectsBadUtf8AndUntrustedHeadersAndAcceptsExistingObjectDataWithoutRetainingIt() {
        invalid(400,headers(),new byte[]{(byte)0xc3,0x28});
        for(var h:List.of(Map.of("content-type",List.of("text/html"),"x-request-id",List.of(TRACE)),
                Map.of("content-type",List.of("application/json")),
                Map.of("content-type",List.of("application/json"),"x-request-id",List.of(TRACE,TRACE)),
                Map.of("content-type",List.of("application/json; charset=ISO-8859-1"),"x-request-id",List.of(TRACE)),
                Map.of("content-type",List.of("application/json"),"x-request-id",List.of("not-a-uuid")))){
            invalid(400,HttpHeaders.of(h,(k,v)->true),payload("PARAM_INVALID","safe"));
        }
        var value=error("PARAM_INVALID","private-message");value.put("data",Map.of("fields",List.of(Map.of("field","content","reason","private-reason"))));
        assertThat(reader.read(400,headers(),json(value)).toString()).doesNotContain("private-message","private-reason","fields");
    }

    @ParameterizedTest @ValueSource(ints={32767,32768,32769})
    void measuresActualErrorEntityBytesIncludingChineseAndEmoji(int bytes) {
        byte[] base=payload("PARAM_INVALID","中文😀");byte[] exact=java.util.Arrays.copyOf(base,bytes);
        java.util.Arrays.fill(exact,base.length,bytes,(byte)' ');
        if(bytes<=32768)assertThat(reader.read(400,headers(),exact).code()).isEqualTo(ErrorCode.PARAM_INVALID);
        else invalid(400,headers(),exact);
    }

    @Test void boundedSubscriberWaitsForValidationAndStopsAfterOneOverflowProbe() throws Exception {
        var subscriber=new AgentStreamErrorReader.BoundedBody();var demand=new AtomicInteger();var cancels=new AtomicInteger();
        subscriber.onSubscribe(subscription(demand,cancels,false));assertThat(demand).hasValue(0);
        subscriber.start();assertThat(demand).hasValue(1);
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[32768])));assertThat(demand).hasValue(2);
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[8192])));
        assertThat(subscriber.receivedBytes()).isEqualTo(32769);
        assertThatThrownBy(()->subscriber.getBody().toCompletableFuture().join()).isInstanceOf(CompletionException.class);
        assertThat(cancels.get()).isGreaterThanOrEqualTo(1);
    }

    @Test void boundedSubscriberHandlesEofReadFailureAndCloseFailureWithoutRetainingCauses() throws Exception {
        var body=new AgentStreamErrorReader.BoundedBody();body.onSubscribe(subscription(new AtomicInteger(),new AtomicInteger(),false));body.start();
        byte[] expected=payload("PARAM_INVALID","中文😀");body.onNext(List.of(ByteBuffer.wrap(expected)));body.onComplete();
        assertThat(body.getBody().toCompletableFuture().join().take()).isEqualTo(expected);body.close();
        var broken=new AgentStreamErrorReader.BoundedBody();broken.onError(new IOException("secret-io"));
        assertThatThrownBy(()->broken.getBody().toCompletableFuture().join()).hasMessageNotContaining("secret-io");
        var failedClose=new AgentStreamErrorReader.BoundedBody();failedClose.onSubscribe(subscription(new AtomicInteger(),new AtomicInteger(),true));
        assertThatThrownBy(failedClose::close).isInstanceOf(IOException.class).hasMessageNotContaining("secret-close").hasNoCause();
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void closeBeforeNetworkSubscriptionCannotConfirmCleanupUntilLateSubscriptionHasStopped(boolean failCancel) throws Exception {
        var body=new AgentStreamErrorReader.BoundedBody();body.close();assertThat(body.cleanupConfirmed()).isFalse();
        var cancels=new AtomicInteger();assertThatCode(()->body.onSubscribe(subscription(new AtomicInteger(),cancels,failCancel))).doesNotThrowAnyException();
        assertThat(cancels).hasValue(1);assertThat(body.cleanupConfirmed()).isEqualTo(!failCancel);
    }

    static Flow.Subscription subscription(AtomicInteger demand,AtomicInteger cancelled,boolean failClose) {
        return new Flow.Subscription(){public void request(long n){demand.incrementAndGet();}public void cancel(){cancelled.incrementAndGet();if(failClose)throw new IllegalStateException("secret-close");}};
    }
    static HttpHeaders headers(){return HttpHeaders.of(Map.of("content-type",List.of("application/json"),"x-request-id",List.of(TRACE)),(k,v)->true);}
    static LinkedHashMap<String,Object> error(String code,String message){var value=new LinkedHashMap<String,Object>();value.put("code",code);value.put("message",message);value.put("data",null);value.put("timestamp","2026-11-14T02:00:00.123Z");value.put("requestId",TRACE);return value;}
    static byte[] payload(String code,String message){return json(error(code,message));}
    static byte[] json(Object value){return JsonMapper.builder().build().writeValueAsBytes(value);}
    void invalid(int status,HttpHeaders headers,byte[] bytes){assertThatThrownBy(()->reader.read(status,headers,bytes)).isInstanceOf(AgentStreamErrorReader.InvalidEnvelope.class).hasMessageNotContaining("sensitive").hasNoCause();}
}
