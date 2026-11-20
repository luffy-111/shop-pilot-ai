package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.EventValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shoppilot.backend.agent.client.AgentStreamClientTests.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentSseReceiverTests {
    static final long LIMIT=16_777_216L;
    static final String ANSWER="  中文😀\ne\u0301🧑‍💻  ";

    @Test void deliversOnlyValidatedNonTerminalEventsInOrderAndPreservesCollection() {
        var receive = receiver(new TraceInput(bytes(success(true, "\n"))));
        var events = new java.util.ArrayList<AgentEvent>();
        var result = (AgentSseReceiver.Complete) receive.receive(events::add);
        assertThat(events).extracting(AgentEvent::getClass).containsExactly(
                AgentEvent.Status.class, AgentEvent.Status.class, AgentEvent.Sources.class,
                AgentEvent.Delta.class, AgentEvent.Delta.class);
        assertThat(events).extracting(event -> event.header().seq()).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(result.result().answer().orElseThrow().text()).isEqualTo(ANSWER);
    }

    @Test void rejectsIllegalFrameBeforeDeliveryAndKeepsEarlierCollection() {
        var events = new java.util.ArrayList<AgentEvent>();
        var receive = receiver(new TraceInput(bytes(prefix("\n") + wire("delta", 9, Map.of("text", "不能交付"), "\n"))));
        var result = (AgentSseReceiver.Incomplete) receive.receive(events::add);
        assertThat(events).extracting(event -> event.header().seq()).containsExactly(1L, 2L, 3L);
        assertThat(result.partialAnswer().orElseThrow().text()).isEqualTo("可信前缀😀");
        assertThat(result.fault()).isEqualTo(AgentSseReceiver.Fault.PROTOCOL_FAILURE);
    }

    @ParameterizedTest @ValueSource(strings={"\n","\r\n"})
    void consumesOneByteChunksAndMultipleUnicodeDeltasWithHeartbeatAfterDone(String newline) {
        byte[] bytes=bytes(heartbeat(newline)+success(true,newline)+heartbeat(newline));
        var input=new TraceInput(new ByteArrayInputStream(bytes),1);var receiver=receiver(input);
        var complete=(AgentSseReceiver.Complete)receiver.receive();
        assertThat(complete.result().answer().orElseThrow().text()).isEqualTo(ANSWER);
        assertThat(complete.result().answer().orElseThrow().deltaCount()).isEqualTo(2);
        assertThat(complete.result().done().header().seq()).isEqualTo(6);
        assertThat(complete.result().sources().orElseThrow().items()).isEmpty();
        assertThat(complete.collector().result()).containsSame(complete.result());
        assertThat(complete.collector().endOfInput()).isSameAs(complete.result());
        assertThat(complete.readBytes()).isEqualTo(bytes.length);assertThat(complete.acceptedBytes()).isEqualTo(bytes.length);
        assertThat(complete.overflowProbe()).isFalse();assertThat(input.closes).hasValue(1);
        assertThat(complete.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
        assertThat(receiver.progress().phase()).isEqualTo(AgentSseReceiver.Phase.COMPLETE);
        assertThat(receiver.progress().processingFinished()).isTrue();
    }

    @ParameterizedTest @ValueSource(ints={8191,8192,8193})
    void usesOneEightKibBufferWithoutDroppingBytesAtReadBoundaries(int size) {
        var input=new TraceInput(bodyAtSize(size,"\n"),Integer.MAX_VALUE);var complete=(AgentSseReceiver.Complete)receiver(input).receive();
        assertThat(complete.readBytes()).isEqualTo(size);assertThat(input.maximumRequested).isEqualTo(8192);
        assertThat(complete.result().answer().orElseThrow().text()).isEqualTo("已验证😀");
        assertThat(input.buffer).isNotNull();assertThat(input.bufferChanged).isFalse();
    }

    @ParameterizedTest @ValueSource(strings={"\n","\r\n"})
    void exactSixteenMibIncludesHeartbeatsAndRequiresOneByteEofProbe(String newline) {
        var input=new TraceInput(bodyAtSize(LIMIT,newline),Integer.MAX_VALUE);var complete=(AgentSseReceiver.Complete)receiver(input).receive();
        assertThat(complete.acceptedBytes()).isEqualTo(16_777_216L);assertThat(complete.readBytes()).isEqualTo(16_777_216L);
        assertThat(input.lastRequested).isEqualTo(1);assertThat(input.maximumRequested).isEqualTo(8192);
        assertThat(complete.overflowProbe()).isFalse();assertThat(complete.result().answer().orElseThrow().text()).isEqualTo("已验证😀");
    }

    @Test void overflowProbeNeverReachesDecoderOrProducesACompletedCollector() {
        var input=new TraceInput(new ConcatenatedInput(bodyAtSize(LIMIT,"\n"),new byte[]{(byte)0xff,'x'}),Integer.MAX_VALUE);
        var failure=(AgentSseReceiver.Incomplete)receiver(input).receive();
        assertThat(failure.fault()).isEqualTo(AgentSseReceiver.Fault.LIMIT_EXCEEDED);
        assertThat(failure.acceptedBytes()).isEqualTo(16_777_216L);assertThat(failure.readBytes()).isEqualTo(16_777_217L);
        assertThat(failure.overflowProbe()).isTrue();assertThat(input.returnedBytes).isEqualTo(16_777_217L);
        assertThat(failure.collector().doneReceived()).isTrue();assertThat(failure.collector().result()).isEmpty();
        assertThat(failure.partialAnswer().orElseThrow().text()).isEqualTo("已验证😀");assertThat(input.closes).hasValue(1);
    }

    @Test void exactEntityLimitDoesNotExcuseAnIncompleteTrailingFrame() {
        var input=new TraceInput(new ConcatenatedInput(bodyAtSize(LIMIT-1,"\n"),new byte[]{':'}),8192);
        var failure=(AgentSseReceiver.Incomplete)receiver(input).receive();
        assertThat(failure.fault()).isEqualTo(AgentSseReceiver.Fault.DECODING_FAILURE);
        assertThat(failure.readBytes()).isEqualTo(16_777_216L);assertThat(failure.acceptedBytes()).isEqualTo(16_777_216L);assertThat(failure.overflowProbe()).isFalse();
        assertThat(failure.collector().doneReceived()).isTrue();assertThat(failure.collector().result()).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings={"SUCCEEDED","PARTIAL","FAILED","INTERRUPTED"})
    void preservesAllFourLegalDoneStatusesWithoutInventingPersistence(String status) {
        String text=status.equals("SUCCEEDED")?success(false,"\n"):prefix("\n")+wire("error",4,Map.of("code","INTERNAL_ERROR","message","错误不是回答","retryable",false),"\n")+done(5,status,"INTERNAL_ERROR","\n");
        var complete=(AgentSseReceiver.Complete)receiver(new TraceInput(bytes(text))).receive();
        assertThat(complete.result().status().name()).isEqualTo(status);
        assertThat(complete.result().answer().orElseThrow().text()).isEqualTo(status.equals("SUCCEEDED")?ANSWER:"可信前缀😀");
        assertThat(complete.toString()).doesNotContain(ANSWER,"可信前缀","persisted");
    }

    @ParameterizedTest @ValueSource(strings={"FAILED","INTERRUPTED"})
    void failureDoneWithoutDeltaDoesNotInventAnAssistantAnswer(String status) {
        String text=wire("error",1,Map.of("code","AGENT_EXECUTION_FAILED","message","失败提示","retryable",false),"\n")+done(2,status,"AGENT_EXECUTION_FAILED","\n");
        var complete=(AgentSseReceiver.Complete)receiver(new TraceInput(bytes(text))).receive();
        assertThat(complete.result().answer()).isEmpty();assertThat(complete.result().error().orElseThrow().message()).isEqualTo("失败提示");
    }

    @ParameterizedTest @ValueSource(strings={" \t\r\n","\u00a0\u0085\u202f\u3000"})
    void whitespaceOnlyDeltasNeverCreateAnEmptyAssistantCandidate(String whitespace) {
        String text=planning(1,"规划","\n")+wire("delta",2,Map.of("text",whitespace),"\n");
        var failure=(AgentSseReceiver.Incomplete)receiver(new TraceInput(bytes(text))).receive();
        assertThat(failure.partialAnswer()).isEmpty();assertThat(failure.collector().result()).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings={"",": heartbeat\n\n","status","delta","error"})
    void naturalEofWithoutLegalDoneCannotCreateAResult(String kind) {
        String text=switch(kind){case "status"->planning(1,"计划","\n");case "delta"->prefix("\n");case "error"->wire("error",1,Map.of("code","INTERNAL_ERROR","message","提示","retryable",false),"\n");default->kind;};
        var failure=(AgentSseReceiver.Incomplete)receiver(new TraceInput(bytes(text))).receive();
        assertThat(failure.fault()).isEqualTo(AgentSseReceiver.Fault.MISSING_DONE);assertThat(failure.collector().result()).isEmpty();
        assertThat(failure.partialAnswer().isPresent()).isEqualTo(kind.equals("delta"));
    }

    @ParameterizedTest @ValueSource(strings={"incomplete","json","utf8","identity","sequence","type","sources","duplicate-done","after-done"})
    void invalidSuffixNeverPollutesThePreviouslyValidatedAnswer(String kind) {
        String start=prefix("\n");byte[] suffix;var expected=AgentSseReceiver.Fault.PROTOCOL_FAILURE;
        switch(kind){
            case "incomplete"->{suffix=bytes("event: done\ndata: {}");expected=AgentSseReceiver.Fault.DECODING_FAILURE;}
            case "json"->{suffix=bytes("event: delta\ndata: {private}\n\n");expected=AgentSseReceiver.Fault.DECODING_FAILURE;}
            case "utf8"->{suffix=new byte[]{(byte)0xff};expected=AgentSseReceiver.Fault.DECODING_FAILURE;}
            case "identity"->suffix=bytes(wire("delta",4,Map.of("execution_id","802","text","非法后缀"),"\n"));
            case "sequence"->suffix=bytes(wire("delta",3,Map.of("text","非法后缀"),"\n"));
            case "type"->suffix=bytes(wire("delta",4,Map.of("text",123),"\n"));
            case "sources"->suffix=bytes(wire("sources",4,Map.of("items",List.of()),"\n"));
            case "duplicate-done"->suffix=bytes(done(4,"SUCCEEDED",null,"\n")+done(5,"SUCCEEDED",null,"\n"));
            default->suffix=bytes(done(4,"SUCCEEDED",null,"\n")+wire("delta",5,Map.of("text","非法后缀"),"\n"));
        }
        var input=new TraceInput(new ConcatenatedInput(new ByteArrayInputStream(bytes(start)),suffix),8192);
        var receiver=receiver(input);var failure=(AgentSseReceiver.Incomplete)receiver.receive();
        assertThat(failure.fault()).isEqualTo(expected);assertThat(failure.collector().result()).isEmpty();
        assertThat(failure.partialAnswer().orElseThrow().text()).isEqualTo("可信前缀😀");
        assertThat(failure.partialAnswer().orElseThrow().deltaCount()).isEqualTo(1);
        assertThat(failure.toString()).doesNotContain("非法后缀","可信前缀","private");
        assertThatThrownBy(receiver::receive).isInstanceOf(IllegalStateException.class).hasNoCause();
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void readFailureRemainsPrimaryEvenIfClosingAlsoFails(boolean closeFails) {
        var input=new TraceInput(bytes(prefix("\n")));input.failAtEof=true;input.failClose=closeFails;
        var receiver=receiver(input);var failure=(AgentSseReceiver.Incomplete)receiver.receive();
        assertThat(failure.fault()).isEqualTo(AgentSseReceiver.Fault.READ_FAILURE);
        assertThat(failure.partialAnswer().orElseThrow().text()).isEqualTo("可信前缀😀");
        assertThat(failure.cleanup()).isEqualTo(closeFails?AgentStreamClient.CleanupState.UNCONFIRMED:AgentStreamClient.CleanupState.CONFIRMED);
        receiver.stop();receiver.stop();assertThat(input.closes).hasValue(1);
    }

    @Test void completeProtocolEvidenceSurvivesCloseFailureAndUsesOriginalCollector() {
        var input=new TraceInput(bytes(success(false,"\n")));input.failClose=true;var receiver=receiver(input);
        var complete=(AgentSseReceiver.Complete)receiver.receive();
        assertThat(complete.collector().result()).containsSame(complete.result());assertThat(complete.result().answer().orElseThrow().text()).isEqualTo(ANSWER);
        assertThat(complete.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
        receiver.stop();assertThat(receiver.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);assertThat(input.closes).hasValue(1);
    }

    @Test void stopBeforeReceiveClosesWithoutReadingOrCompletingAndCannotBeRestarted() {
        var input=new TraceInput(bytes(success(false,"\n")));var receiver=receiver(input);
        receiver.stop();receiver.stop();assertThat(receiver.progress().processingFinished()).isFalse();
        var failure=(AgentSseReceiver.Incomplete)receiver.receive();
        assertThat(failure.fault()).isEqualTo(AgentSseReceiver.Fault.STOPPED);assertThat(input.reads).hasValue(0);assertThat(input.closes).hasValue(1);
        assertThat(failure.collector().result()).isEmpty();assertThat(receiver.progress().processingFinished()).isTrue();
        assertThatThrownBy(receiver::receive).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void stopReturningDoesNotProveThatBlockedReadOrReceiverHasExited(boolean closeFails) throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var input=new TraceInput(new byte[0]){@Override public int read(byte[] b,int o,int n)throws IOException{entered.countDown();await(release);return -1;}};
        input.failClose=closeFails;
        var receiver=receiver(input);var receive=new FutureTask<>(receiver::receive);var task=new Thread(receive,"receiver-test-reader");task.start();
        try{
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();assertThat(receiver.progress().phase()).isEqualTo(AgentSseReceiver.Phase.READING);
            assertThatThrownBy(receiver::receive).isInstanceOf(IllegalStateException.class);assertThat(input.closes).hasValue(0);
            receiver.stop();receiver.stop();assertThat(receiver.progress().processingFinished()).isFalse();assertThat(receive.isDone()).isFalse();
            assertThat(receiver.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
        }finally{release.countDown();task.join(5000);}
        assertThat(task.isAlive()).isFalse();var failure=(AgentSseReceiver.Incomplete)receive.get();assertThat(failure.fault()).isEqualTo(AgentSseReceiver.Fault.STOPPED);
        assertThat(failure.collector().result()).isEmpty();assertThat(receiver.progress().processingFinished()).isTrue();
        assertThat(receiver.cleanup()).isEqualTo(closeFails?AgentStreamClient.CleanupState.UNCONFIRMED:AgentStreamClient.CleanupState.CONFIRMED);
    }

    @Test void stopAfterEofChecksBeginCannotEraseACompleteProtocolResultOrHoldTheStateLockDuringClose() throws Exception {
        var closing=new CountDownLatch(1);var release=new CountDownLatch(1);
        var input=new TraceInput(bytes(success(false,"\n"))){@Override public void close()throws IOException{closing.countDown();await(release);super.close();}};
        var receiver=receiver(input);var receive=new FutureTask<>(receiver::receive);var task=new Thread(receive);task.start();
        try{
            assertThat(closing.await(5,TimeUnit.SECONDS)).isTrue();assertThat(receiver.progress().phase()).isEqualTo(AgentSseReceiver.Phase.COMPLETE);
            receiver.stop();assertThat(receiver.progress().stopRequested()).isTrue();assertThat(receiver.progress().processingFinished()).isFalse();
            assertThat(receiver.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
        }finally{release.countDown();task.join(5000);}
        assertThat(receive.get()).isInstanceOf(AgentSseReceiver.Complete.class);assertThat(receiver.progress().processingFinished()).isTrue();
    }

    @Test void oneResponseCannotBeAcceptedByTwoReceivers() {
        var input=new TraceInput(bytes(success(false,"\n")));var response=response(input);var first=new AgentSseReceiver(response,context());
        assertThatThrownBy(()->new AgentSseReceiver(response,context())).isInstanceOf(IllegalStateException.class).hasNoCause();
        assertThat(input.closes).hasValue(0);assertThat(first.receive()).isInstanceOf(AgentSseReceiver.Complete.class);
        assertThatThrownBy(()->new AgentSseReceiver(response,context())).isInstanceOf(IllegalStateException.class);
    }

    @Test void sameReadBlockDeliversAllLegalEventsAndStopsAtFirstInvalidEvent() {
        String valid=success(false,"\n");var input=new TraceInput(bytes(valid));var complete=(AgentSseReceiver.Complete)receiver(input).receive();
        assertThat(input.reads).hasValue(2);assertThat(complete.result().answer().orElseThrow().text()).isEqualTo(ANSWER);
        String broken=prefix("\n")+wire("delta",4,Map.of("text",42),"\n")+wire("delta",5,Map.of("text","不得消费"),"\n")+done(6,"SUCCEEDED",null,"\n");
        var failure=(AgentSseReceiver.Incomplete)receiver(new TraceInput(bytes(broken))).receive();
        assertThat(failure.partialAnswer().orElseThrow().text()).isEqualTo("可信前缀😀");assertThat(failure.collector().doneReceived()).isFalse();
    }

    static AgentSseReceiver receiver(TraceInput input){return new AgentSseReceiver(response(input),context());}
    static EventValidator.TrustedContext context(){return new EventValidator.TrustedContext(ID,"801","701");}
    static AgentStreamClient.StreamResponse response(InputStream input) {
        HttpClient http=mock(HttpClient.class);
        when(http.sendAsync(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<AgentStreamClient.WireBody>>any())).thenAnswer(inv->{
            HttpRequest request=inv.getArgument(0);HttpResponse.BodyHandler<AgentStreamClient.WireBody> handler=inv.getArgument(1);handler.apply(info(200,sseHeaders()));
            return CompletableFuture.completedFuture(new LocalResponse(request,new AgentStreamClient.StreamBody(input)));
        });
        var client=new AgentStreamClient(http,URI.create("http://agent.test"),auth(),Clock.fixed(NOW,ZoneOffset.UTC),new AgentStreamErrorReader(JSON));
        return (AgentStreamClient.StreamResponse)client.newCall(prepared(NOW.plusSeconds(180)),grant()).open();
    }
    record LocalResponse(HttpRequest request,AgentStreamClient.WireBody body) implements HttpResponse<AgentStreamClient.WireBody> {
        public int statusCode(){return 200;}public HttpHeaders headers(){return sseHeaders();}public Optional<HttpResponse<AgentStreamClient.WireBody>> previousResponse(){return Optional.empty();}
        public Optional<SSLSession> sslSession(){return Optional.empty();}public URI uri(){return request.uri();}public HttpClient.Version version(){return HttpClient.Version.HTTP_1_1;}
    }
    static String planning(long seq,String message,String newline){return wire("status",seq,Map.of("stage","planning","message",message),newline);}
    static String prefix(String newline){return planning(1,"规划",newline)+wire("status",2,Map.of("stage","generating","message","生成"),newline)+wire("delta",3,Map.of("text","可信前缀😀"),newline);}
    static String success(boolean sources,String newline){long seq=3;String value=planning(1,"规划",newline)+wire("status",2,Map.of("stage","generating","message","生成"),newline);if(sources)value+=wire("sources",seq++,Map.of("items",List.of()),newline);value+=wire("delta",seq++,Map.of("text","  中文😀\n"),newline)+wire("delta",seq++,Map.of("text","e\u0301🧑‍💻  "),newline);return value+done(seq,"SUCCEEDED",null,newline);}
    static String done(long seq,String status,String error,String newline){var result=new LinkedHashMap<String,Object>();for(String field:List.of("model_provider","model_name","prompt_tokens","completion_tokens","resolved_context"))result.put(field,null);result.put("model_usage",List.of());result.put("tool_calls",List.of());result.put("error_code",error);result.put("error_message",error==null?null:"脱敏提示");return wire("done",seq,Map.of("status",status,"execution_result",result),newline);}
    static String wire(String event,long seq,Map<String,?> fields,String newline){var value=new LinkedHashMap<String,Object>();value.put("requestId",ID);value.put("execution_id","801");value.put("conversation_id","701");value.put("seq",seq);value.put("timestamp",NOW.toString());value.putAll(fields);return "event: "+event+newline+"data: "+JSON.writeValueAsString(value)+newline+newline;}
    static String heartbeat(String newline){return ": heartbeat"+newline+newline;}
    static byte[] bytes(String text){return text.getBytes(StandardCharsets.UTF_8);}
    static InputStream bodyAtSize(long size,String newline){
        String tail=wire("status",2,Map.of("stage","generating","message","生成"),newline)+wire("delta",3,Map.of("text","已验证😀"),newline)+done(4,"SUCCEEDED",null,newline);
        byte[] heartbeat=bytes(heartbeat(newline));byte[] base=bytes(planning(1,"规划",newline)+tail);
        int padding=(int)((size-base.length)%heartbeat.length);byte[] prefix=bytes(planning(1,"规划"+"x".repeat(padding),newline)+tail);
        assertThat((size-prefix.length)%heartbeat.length).isZero();return new GeneratedBody(prefix,heartbeat,size);
    }
    static final class GeneratedBody extends InputStream {
        final byte[] prefix,heartbeat;final long size;long position;
        GeneratedBody(byte[] prefix,byte[] heartbeat,long size){this.prefix=prefix;this.heartbeat=heartbeat;this.size=size;}
        @Override public int read(){if(position==size)return -1;return position<prefix.length?prefix[(int)position++]&255:heartbeat[(int)((position++-prefix.length)%heartbeat.length)]&255;}
        @Override public int read(byte[] target,int off,int length){if(position==size)return -1;int count=(int)Math.min(length,size-position);for(int i=0;i<count;i++)target[off+i]=(byte)read();return count;}
    }
    static final class ConcatenatedInput extends InputStream {
        final InputStream first;final byte[] suffix;int position;boolean firstEnded;
        ConcatenatedInput(InputStream first,byte[] suffix){this.first=first;this.suffix=suffix;}
        @Override public int read()throws IOException{if(!firstEnded){int value=first.read();if(value!=-1)return value;firstEnded=true;}return position<suffix.length?suffix[position++]&255:-1;}
        @Override public int read(byte[] b,int o,int n)throws IOException{if(!firstEnded){int count=first.read(b,o,n);if(count!=-1)return count;firstEnded=true;}if(position==suffix.length)return -1;int count=Math.min(n,suffix.length-position);System.arraycopy(suffix,position,b,o,count);position+=count;return count;}
        @Override public void close()throws IOException{first.close();}
    }
    static class TraceInput extends InputStream {
        final InputStream delegate;final int chunk;final AtomicInteger closes=new AtomicInteger(),reads=new AtomicInteger();
        boolean failAtEof,failClose,bufferChanged;byte[] buffer;int maximumRequested,lastRequested;long returnedBytes;
        TraceInput(byte[] bytes){this(new ByteArrayInputStream(bytes),8192);}TraceInput(InputStream delegate,int chunk){this.delegate=delegate;this.chunk=chunk;}
        @Override public int read()throws IOException{throw new IOException("single-byte read must still use the shared buffer");}
        @Override public int read(byte[] b,int o,int n)throws IOException{reads.incrementAndGet();maximumRequested=Math.max(maximumRequested,n);lastRequested=n;if(buffer==null)buffer=b;else bufferChanged|=buffer!=b;int count=delegate.read(b,o,Math.min(n,chunk));if(count<0&&failAtEof)throw new IOException("private-read-secret");if(count>0)returnedBytes+=count;return count;}
        @Override public void close()throws IOException{closes.incrementAndGet();delegate.close();if(failClose)throw new IOException("private-close-secret");}
    }
    static void await(CountDownLatch latch)throws IOException{try{if(!latch.await(5,TimeUnit.SECONDS))throw new IOException("test coordination timed out");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("test interrupted");}}
}
