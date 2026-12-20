package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings({"unchecked", "rawtypes"})
class AgentStreamClientTests {
    static final String ID="11111111-1111-1111-1111-111111111111", GRANT="g".repeat(43), KEY="test-java-to-python";
    static final Instant NOW=Instant.parse("2026-11-14T02:00:00.123Z");
    static final JsonMapper JSON=JsonMapper.builder().build();
    final FakeClock clock=new FakeClock();
    final AtomicLong nanos=new AtomicLong();
    final HttpClient http=mock(HttpClient.class);
    final AtomicInteger sends=new AtomicInteger();
    final CompletableFuture<HttpResponse<Object>> network=new CompletableFuture<>();
    HttpRequest request;
    HttpResponse.BodyHandler<Object> handler;
    AgentStreamClient.Waiter waiter=new AgentStreamClient.Waiter(){public <T>T await(CompletableFuture<T> f,long n)throws Exception{return f.get(n,TimeUnit.NANOSECONDS);}};

    @SuppressWarnings("unchecked") void wire() {
        when(http.sendAsync(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(call->{
            sends.incrementAndGet();request=call.getArgument(0);handler=call.getArgument(1);return network;
        });
    }
    AgentStreamClient client(){return new AgentStreamClient(http,URI.create("http://agent.test"),auth(),clock,new AgentStreamErrorReader(JSON),nanos::get,waiter);}
    AgentStreamClient.Call call(){return client().newCall(prepared(NOW.plusSeconds(180)),grant());}

    @ParameterizedTest @ValueSource(strings = {"missing", "unexpected", "duplicate", "valid"})
    void internalResponseProfileMustMatchTheInjectedMode(String scenario) throws Exception {
        wire();
        var headers = new LinkedHashMap<>(sseHeaders().map());
        if (!scenario.equals("missing")) {
            headers.put("X-ShopPilot-Internal-SSE", scenario.equals("duplicate")
                    ? List.of("b3-3", "b3-3") : List.of("b3-3"));
        }
        var body = new TrackingStream(new byte[0], false);
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            handler = inv.getArgument(1);
            respond(200, HttpHeaders.of(headers, (k, v) -> true), body);
            return network;
        });
        var result = client().newCall(prepared(NOW.plusSeconds(180)), grant(), !scenario.equals("unexpected")).open();
        if (scenario.equals("valid")) ((AgentStreamClient.StreamResponse) result).close();
        else assertFailure(result, AgentStreamClient.FailureKind.HTTP_PROTOCOL_ERROR);
        assertThat(body.reads).hasValue(0);
        assertThat(body.closes).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({"b3-4-semantic-v1,b3-4-semantic-v1", "b3-4-semantic-v1,b3-3", "b3-4-semantic-v1,unknown",
                "b3-4-semantic-v1,duplicate", "b3-4-semantic-v1,missing", "p11-unified-v1,p11-unified-v1",
                "p11-unified-v1,b3-4-semantic-v1", "p11-unified-v1,b3-3", "p11-unified-v1,duplicate",
                "b3-4-semantic-v1,p11-unified-v1"})
    void semanticNegotiationDoesNotDowngradeOrReadMismatchedBodies(String requested, String profile) throws Exception {
        var headers = new LinkedHashMap<>(sseHeaders().map());
        if (!profile.equals("missing")) {
            headers.put("X-ShopPilot-Internal-SSE", profile.equals("duplicate")
                    ? List.of(requested, requested) : List.of(profile));
        }
        var body = new TrackingStream(new byte[0], false);
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            request = inv.getArgument(0);
            handler = inv.getArgument(1);
            respond(200, HttpHeaders.of(headers, (key, value) -> true), body);
            return network;
        });
        var semanticClient = new AgentStreamClient(http, URI.create("http://agent.test"), auth(), clock,
                new AgentStreamErrorReader(JSON), requested);
        var result = semanticClient.newCall(prepared(NOW.plusSeconds(180)), grant(), true).open();
        assertThat(request.headers().allValues("X-ShopPilot-Internal-SSE")).containsExactly(requested);
        assertThat(request.headers().allValues("X-ShopPilot-Worker-Mode")).containsExactly("real");
        if (profile.equals(requested)) {
            try (var stream = (AgentStreamClient.StreamResponse) result) {
                assertThat(stream.semantic()).isTrue();
                assertThat(stream.unified()).isEqualTo(requested.equals("p11-unified-v1"));
            }
        } else {
            assertFailure(result, AgentStreamClient.FailureKind.HTTP_PROTOCOL_ERROR);
        }
        assertThat(body.reads).hasValue(0);
        assertThat(body.closes).hasValue(1);
    }

    @Test void sendsExactPreparedBytesAndOnlyFrozenHeadersOnceAndPublisherCannotReplay() throws Exception {
        wire();var prepared=prepared(NOW.plusSeconds(180));byte[] expected=prepared.body();var call=client().newCall(prepared,grant());
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{sends.incrementAndGet();request=inv.getArgument(0);handler=inv.getArgument(1);respond(200,sseHeaders(),new TrackingStream(new byte[0],false));return network;});
        var stream=(AgentStreamClient.StreamResponse)call.open();
        assertThat(request.uri().toString()).isEqualTo("http://agent.test/internal/v1/agent/stream");assertThat(request.method()).isEqualTo("POST");
        assertThat(request.headers().map()).hasSize(6);assertThat(request.headers().firstValue("Content-Type")).contains("application/json; charset=utf-8");
        assertThat(request.headers().firstValue("X-ShopPilot-Worker-Mode")).contains("mock");
        assertThat(request.headers().firstValue("Accept")).contains("text/event-stream");assertThat(request.headers().firstValue("X-Service-Key")).contains(KEY);
        assertThat(request.headers().firstValue("X-Execution-Grant")).contains(GRANT);assertThat(request.headers().firstValue("X-Request-ID")).contains(ID);
        assertThat(request.timeout()).isEmpty();assertThat(request.headers().firstValue("Authorization")).isEmpty();assertThat(request.headers().firstValue("Cookie")).isEmpty();
        var subscriber=new PublisherCapture();request.bodyPublisher().orElseThrow().subscribe(subscriber);
        assertThat(subscriber.bytes()).isEqualTo(expected);assertThat(request.bodyPublisher().orElseThrow().contentLength()).isEqualTo(expected.length);
        assertThat(JSON.readTree(subscriber.bytes()).propertyNames()).containsExactlyInAnyOrder("execution_id","conversation_id","user_id","merchant_id","question","history","resolved_context","deadline_at");
        var replay=new PublisherCapture();request.bodyPublisher().orElseThrow().subscribe(replay);assertThat(replay.failure).isNotNull();assertThat(replay.bytes()).isEmpty();
        assertThat(call.bodySubscriptions()).isEqualTo(2);assertFailure(call.open(),AgentStreamClient.FailureKind.LOCAL_REQUEST_ERROR);assertThat(sends).hasValue(1);stream.close();
    }

    @ParameterizedTest @ValueSource(strings={"grant-id","missing","oversize","expired"})
    void rejectsInvalidLocalInputsWithoutDispatch(String kind) throws Exception {
        wire();var p=prepared(kind.equals("expired")?NOW:NOW.plusSeconds(180));var grant=kind.equals("grant-id")?new ExecutionGrantService.IssuedGrant(GRANT,802L):grant();
        if(kind.equals("oversize")){var field=p.getClass().getDeclaredField("body");field.setAccessible(true);field.set(p,new byte[1048577]);}
        var call=client().newCall(kind.equals("missing")?null:p,grant);var result=call.open();
        assertFailure(result,kind.equals("expired")?AgentStreamClient.FailureKind.DEADLINE_EXCEEDED:AgentStreamClient.FailureKind.LOCAL_REQUEST_ERROR);assertThat(sends).hasValue(0);
    }

    @Test void concurrentOpenAndCancelBeforeDispatchCannotStartSecondRequest() throws Exception {
        wire();var started=new CountDownLatch(1);var release=new CountDownLatch(1);
        waiter=new AgentStreamClient.Waiter(){public <T>T await(CompletableFuture<T> f,long n)throws Exception{started.countDown();release.await(5,TimeUnit.SECONDS);throw new CancellationException();}};
        final var active=call();var thread=new FutureTask<>(active::open);var t=new Thread(thread);t.start();
        try{assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();assertFailure(active.open(),AgentStreamClient.FailureKind.LOCAL_REQUEST_ERROR);active.cancel();}
        finally{release.countDown();t.join(5000);}
        assertThat(sends).hasValue(1);assertThat(t.isAlive()).isFalse();
        var before=call();before.cancel();assertFailure(before.open(),AgentStreamClient.FailureKind.CANCELLED);assertThat(sends).hasValue(1);
    }

    @ParameterizedTest @ValueSource(strings={"missing-id","double-id","bad-id","wrong-id","wrong-type","double-type","charset","201","204","302"})
    void rejectsInvalidHeadersAndClosesWithoutReadingBody(String kind) {
        wire();var headers=new LinkedHashMap<String,List<String>>(sseHeaders().map());int status=200;
        switch(kind){case "missing-id"->headers.remove("x-request-id");case "double-id"->headers.put("x-request-id",List.of(ID,ID));case "bad-id"->headers.put("x-request-id",List.of("bad"));
            case "wrong-id"->headers.put("x-request-id",List.of(AgentStreamErrorReaderTests.TRACE));case "wrong-type"->headers.put("content-type",List.of("application/json"));
            case "double-type"->headers.put("content-type",List.of("text/event-stream","text/event-stream"));case "charset"->headers.put("content-type",List.of("text/event-stream; charset=latin1"));default->status=Integer.parseInt(kind);}
        var body=new TrackingStream(new byte[0],false);final int code=status;
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);respond(code,HttpHeaders.of(headers,(k,v)->true),body);return network;});
        var call=call();assertFailure(call.open(),AgentStreamClient.FailureKind.HTTP_PROTOCOL_ERROR);assertThat(body.reads).hasValue(0);assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
    }

    @Test void validStreamIsNotReadAndIsOwnedUntilIdempotentCloseAndCancelledReadCannotLookLikeEof() throws Exception {
        wire();var body=new TrackingStream("data: unparsed\n\n".getBytes(),false);
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);respond(200,sseHeaders(),body);return network;});
        var call=call();var result=(AgentStreamClient.StreamResponse)call.open();assertThat(body.reads).hasValue(0);assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.ACTIVE);
        call.cancel();result.close();assertThat(body.closes).hasValue(1);assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
        assertThatThrownBy(()->result.body().read()).isInstanceOf(IOException.class).hasNoCause();
    }

    @Test void streamCloseFailureIsSanitizedAndNeverReportedAsConfirmed() throws Exception {
        wire();var body=new TrackingStream(new byte[0],true);
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);respond(200,sseHeaders(),body);return network;});
        var call=call();var stream=(AgentStreamClient.StreamResponse)call.open();assertThatThrownBy(stream::close).isInstanceOf(IOException.class).hasNoCause().hasMessageNotContaining("private");
        stream.close();assertThat(body.closes).hasValue(1);assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
    }

    @ParameterizedTest @MethodSource("com.shoppilot.backend.agent.client.AgentStreamErrorReaderTests#pairs")
    void trustedErrorsAreTypedAndCloseFailureCannotReplaceTheirAttributes(int status,String code) {
        wire();when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);respondError(status,AgentStreamErrorReaderTests.headers(),AgentStreamErrorReaderTests.payload(code,"private"),true);return network;});
        var call=call();var failure=(AgentStreamClient.Failure)call.open();assertThat(failure.kind()).isEqualTo(AgentStreamClient.FailureKind.REJECTED);
        assertThat(failure.rejection().httpStatus()).isEqualTo(status);assertThat(failure.rejection().code().name()).isEqualTo(code);assertThat(failure.rejection().requestId()).isEqualTo(AgentStreamErrorReaderTests.TRACE);
        assertThat(failure.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);assertThat(failure.toString()).doesNotContain("private",GRANT,KEY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"trusted", "missing-field", "bad-id", "mismatched-id", "wrong-code", "wrong-media"})
    void j01TimeoutRequiresTheValidatedHttpCodeEnvelopeAndResponseId(String form) {
        wire();
        var fields = AgentStreamErrorReaderTests.error("AGENT_TIMEOUT", "private");
        HttpHeaders headers = AgentStreamErrorReaderTests.headers();
        switch (form) {
            case "missing-field" -> fields.remove("timestamp");
            case "bad-id" -> fields.put("requestId", "not-a-uuid");
            case "mismatched-id" -> fields.put("requestId", ID);
            case "wrong-code" -> fields.put("code", "INTERNAL_ERROR");
            case "wrong-media" -> headers = HttpHeaders.of(Map.of("Content-Type", List.of("text/plain"),
                    "X-Request-ID", List.of(AgentStreamErrorReaderTests.TRACE)), (key, value) -> true);
            default -> { }
        }
        var responseHeaders = headers;
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            handler = call.getArgument(1);
            respondError(504, responseHeaders, JSON.writeValueAsBytes(fields), false);
            return network;
        });
        var actual = (AgentStreamClient.Failure) call().open();
        if (form.equals("trusted")) {
            assertThat(actual.kind()).isEqualTo(AgentStreamClient.FailureKind.REJECTED);
            assertThat(actual.rejection().httpStatus()).isEqualTo(504);
            assertThat(actual.rejection().code().name()).isEqualTo("AGENT_TIMEOUT");
        } else {
            var expected = form.equals("wrong-media") ? AgentStreamClient.FailureKind.HTTP_PROTOCOL_ERROR
                    : AgentStreamClient.FailureKind.INVALID_ERROR_ENVELOPE;
            assertThat(actual.kind()).isEqualTo(expected);
            assertThat(actual.rejection()).isNull();
        }
    }

    @ParameterizedTest @ValueSource(strings={"connect","connect-timeout","read","protocol","other","interrupt"})
    void nativeFailuresAreDistinctAndNeverExposeRawCause(String kind) {
        wire();Throwable error=switch(kind){case "connect"->new ConnectException("private");case "connect-timeout"->new HttpConnectTimeoutException("private");case "protocol"->new ProtocolException("private");case "read"->new IOException("private");case "interrupt"->new CancellationException("private");default->new IllegalStateException("private");};
        network.completeExceptionally(error);var result=call().open();
        var expected=switch(kind){case "connect","connect-timeout"->AgentStreamClient.FailureKind.CONNECTION_FAILURE;case "protocol"->AgentStreamClient.FailureKind.HTTP_PROTOCOL_ERROR;case "interrupt"->AgentStreamClient.FailureKind.CANCELLED;case "read"->AgentStreamClient.FailureKind.READ_INTERRUPTED;default->AgentStreamClient.FailureKind.LOCAL_REQUEST_ERROR;};
        assertFailure(result,expected);assertThat(result.toString()).doesNotContain("private");assertThat(sends).hasValue(1);
    }

    @ParameterizedTest @ValueSource(strings={"connect-timeout","reset","header-timeout"})
    void settledBeforeHeadersReleasesLocalSlotAndFencesLateBody(String failure) {
        wire();
        if (failure.equals("header-timeout")) {
            waiter = new AgentStreamClient.Waiter() {
                public <T> T await(CompletableFuture<T> future, long remaining) throws TimeoutException {
                    nanos.addAndGet(remaining);
                    throw new TimeoutException();
                }
            };
        } else {
            network.completeExceptionally(failure.equals("reset") ? new IOException() : new HttpConnectTimeoutException("timeout"));
        }
        var attempt = call();
        var result = attempt.open();
        if (failure.equals("header-timeout")) assertThat(result).isInstanceOf(AgentStreamClient.HeaderTimeout.class);
        else assertFailure(result, failure.equals("reset") ? AgentStreamClient.FailureKind.READ_INTERRUPTED
                : AgentStreamClient.FailureKind.CONNECTION_FAILURE);
        assertThat(attempt.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
        assertThatThrownBy(() -> handler.apply(info(200, sseHeaders()))).isInstanceOf(CancellationException.class);
    }

    @Test void headerBudgetNeverResetsAndBusinessDeadlineHasPriority() {
        wire();var waits=new ArrayList<Long>();waiter=new AgentStreamClient.Waiter(){public <T>T await(CompletableFuture<T> f,long n)throws Exception{waits.add(n);nanos.addAndGet(n);clock.advance(Duration.ofNanos(n));throw new TimeoutException();}};
        assertThat(call().open()).isInstanceOf(AgentStreamClient.HeaderTimeout.class);assertThat(waits).containsExactly(10_000_000_000L);assertThat(sends).hasValue(1);
        reset(http);network.obtrudeValue(null); // 下一 Call 使用独立的未完成 Future。
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenReturn(new CompletableFuture<>());
        var result=client().newCall(prepared(clock.instant().plusSeconds(2)),grant()).open();assertFailure(result,AgentStreamClient.FailureKind.DEADLINE_EXCEEDED);
    }

    @Test void headersArrivingAfterOriginalDeadlineAreRejectedWithoutSseRead() {
        wire();var body=new TrackingStream(new byte[0],false);when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);clock.advance(Duration.ofSeconds(180));respond(200,sseHeaders(),body);return network;});
        assertFailure(call().open(),AgentStreamClient.FailureKind.DEADLINE_EXCEEDED);assertThat(body.reads).hasValue(0);assertThat(body.closes).hasValue(1);
    }

    @Test void readErrorReportedAfterBusinessDeadlineKeepsTheDeadlineFact() {
        wire();when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{clock.advance(Duration.ofSeconds(180));network.completeExceptionally(new IOException("private"));return network;});
        assertFailure(call().open(),AgentStreamClient.FailureKind.DEADLINE_EXCEEDED);
    }

    @Test void cancellationFailureCannotEscapeAsARawExceptionOrClaimResourceRelease() {
        wire();var unresolved=new CompletableFuture<HttpResponse<Object>>(){@Override public boolean cancel(boolean interrupt){throw new IllegalStateException("private-future-cancel");}};
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenReturn(unresolved);
        waiter=new AgentStreamClient.Waiter(){public <T>T await(CompletableFuture<T> f,long n)throws Exception{nanos.addAndGet(n);throw new TimeoutException();}};
        var call=call();var result=call.open();assertThat(result).isInstanceOf(AgentStreamClient.HeaderTimeout.class);assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);assertThat(result.toString()).doesNotContain("private");
    }

    @Test void rejectedHeadersCannotReportCleanupBeforeLateBodySubscriptionActuallyCancels() {
        wire();var late=new AtomicReference<HttpResponse.BodySubscriber<Object>>();
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);late.set(handler.apply(info(302,AgentStreamErrorReaderTests.headers())));return network;});
        var call=call();assertFailure(call.open(),AgentStreamClient.FailureKind.HTTP_PROTOCOL_ERROR);assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
        late.get().onSubscribe(AgentStreamErrorReaderTests.subscription(new AtomicInteger(),new AtomicInteger(),false));assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
    }

    @Test void errorBodyWaitUsesRemainingOriginalDeadlineRatherThanNewHeaderOrIdleTimeout() {
        wire();when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);handler.apply(info(400,AgentStreamErrorReaderTests.headers()));return network;});
        waiter=new AgentStreamClient.Waiter(){public <T>T await(CompletableFuture<T> f,long n)throws Exception{if(f.isDone())return f.get();assertThat(n).isEqualTo(180_000_000_000L);clock.advance(Duration.ofSeconds(180));throw new TimeoutException();}};
        assertFailure(call().open(),AgentStreamClient.FailureKind.DEADLINE_EXCEEDED);
    }

    @Test void headerBudgetIsRemovedAfterHeadersAndDoesNotBecomeAnSseIdleOrErrorReadTimeout() throws Exception {
        wire();var subscriber=new AtomicReference<HttpResponse.BodySubscriber<Object>>();
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);nanos.addAndGet(9_000_000_000L);clock.advance(Duration.ofSeconds(9));var body=handler.apply(info(400,AgentStreamErrorReaderTests.headers()));subscriber.set(body);body.onSubscribe(AgentStreamErrorReaderTests.subscription(new AtomicInteger(),new AtomicInteger(),false));body.getBody().whenComplete((v,e)->network.complete(response(400,AgentStreamErrorReaderTests.headers(),v)));return network;});
        waiter=new AgentStreamClient.Waiter(){public <T>T await(CompletableFuture<T> f,long n)throws Exception{
            if(!f.isDone()){assertThat(n).isEqualTo(171_000_000_000L);nanos.addAndGet(20_000_000_000L);clock.advance(Duration.ofSeconds(20));subscriber.get().onNext(List.of(ByteBuffer.wrap(AgentStreamErrorReaderTests.payload("PARAM_INVALID","safe"))));subscriber.get().onComplete();}return f.get();}};
        assertFailure(call().open(),AgentStreamClient.FailureKind.REJECTED);
        reset(http);var second=new CompletableFuture<HttpResponse<Object>>();var raw=new TrackingStream(new byte[]{1},false);
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{var bodyHandler=(HttpResponse.BodyHandler<Object>)inv.getArgument(1);bodyHandler.apply(info(200,sseHeaders()));second.complete(response(200,sseHeaders(),new AgentStreamClient.StreamBody(raw)));return second;});
        var call=call();var stream=(AgentStreamClient.StreamResponse)call.open();clock.advance(Duration.ofSeconds(30));nanos.addAndGet(30_000_000_000L);assertThat(stream.body().read()).isEqualTo(1);stream.close();
    }

    @Test void resourceClosureMustFinishBeforeItCanBeReportedAsConfirmed() throws Exception {
        wire();var entered=new CountDownLatch(1);var released=new CountDownLatch(1);
        var raw=new TrackingStream(new byte[0],false){@Override public void close()throws IOException{entered.countDown();try{if(!released.await(5,TimeUnit.SECONDS))throw new IOException();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException();}super.close();}};
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);respond(200,sseHeaders(),raw);return network;});
        var call=call();var stream=(AgentStreamClient.StreamResponse)call.open();var closer=new FutureTask<Void>(()->{stream.close();return null;});var task=new Thread(closer);task.start();
        try{assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);call.cancel();assertThat(raw.closes).hasValue(0);}
        finally{released.countDown();task.join(5000);}closer.get();assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);assertThat(raw.closes).hasValue(1);
    }

    @Test void closingStreamCannotConfirmCleanupWhileAReadOperationIsStillActive() throws Exception {
        wire();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var raw=new TrackingStream(new byte[0],false){@Override public synchronized int read(byte[] bytes,int off,int len){entered.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}return -1;}};
        when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);respond(200,sseHeaders(),raw);return network;});
        var call=call();var stream=(AgentStreamClient.StreamResponse)call.open();var read=new FutureTask<Void>(()->{assertThatThrownBy(()->stream.body().read()).isInstanceOf(IOException.class).hasNoCause();return null;});var task=new Thread(read);task.start();
        try{assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();call.cancel();assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);}
        finally{release.countDown();task.join(5000);}read.get();assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);assertThat(raw.closes).hasValue(1);
    }

    @ParameterizedTest @ValueSource(strings={"invalid","overflow","read-interrupted"})
    void untrustedErrorBodiesCannotBecomeBusinessRejections(String kind) {
        wire();when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);var body=handler.apply(info(400,AgentStreamErrorReaderTests.headers()));var emitted=new AtomicBoolean();body.onSubscribe(new Flow.Subscription(){public void request(long n){if(emitted.compareAndSet(false,true)){if(kind.equals("read-interrupted"))body.onError(new IOException("private"));else{body.onNext(List.of(ByteBuffer.wrap(kind.equals("overflow")?new byte[32769]:new byte[]{'n','o'})));body.onComplete();}}}public void cancel(){}});body.getBody().whenComplete((v,e)->{if(e!=null)network.completeExceptionally(e);else network.complete(response(400,AgentStreamErrorReaderTests.headers(),v));});return network;});
        assertFailure(call().open(),kind.equals("read-interrupted")?AgentStreamClient.FailureKind.READ_INTERRUPTED:AgentStreamClient.FailureKind.INVALID_ERROR_ENVELOPE);
    }

    @Test void delayedFutureCannotLeakResponseAfterCancelOrHeaderTimeout() throws Exception {
        var late=new CompletableFuture<HttpResponse<Object>>(){@Override public boolean cancel(boolean interrupt){return false;}};
        wire();when(http.sendAsync(any(),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{handler=inv.getArgument(1);return late;});
        waiter=new AgentStreamClient.Waiter(){public <T>T await(CompletableFuture<T> f,long n)throws Exception{nanos.addAndGet(n);throw new TimeoutException();}};
        var call=call();assertThat(call.open()).isInstanceOf(AgentStreamClient.HeaderTimeout.class);assertThat(call.cleanup()).isNotEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
        var subscriber=handler.apply(info(200,sseHeaders()));
        subscriber.getBody().whenComplete((value,error)->late.complete(response(200,sseHeaders(),value))); // 迟到头会创建流，但不得交出。
        subscriber.onSubscribe(AgentStreamErrorReaderTests.subscription(new AtomicInteger(),new AtomicInteger(),false));subscriber.onComplete();
        var lateBody=(AgentStreamClient.StreamBody)late.get().body();
        assertThatThrownBy(()->lateBody.stream().read()).isInstanceOf(IOException.class);
        assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
    }

    void respond(int status,HttpHeaders headers,TrackingStream stream) {
        // 测试替身仍经 BodyHandler 创建真实 BodySubscriber；成功流替换只用于可控关闭异常。
        var subscriber=handler.apply(info(status,headers));
        if(status==200){var body=new AgentStreamClient.StreamBody(stream);network.complete(response(status,headers,body));}
        else {subscriber.onSubscribe(AgentStreamErrorReaderTests.subscription(new AtomicInteger(),new AtomicInteger(),false));subscriber.onComplete();subscriber.getBody().whenComplete((v,e)->{if(e!=null)network.completeExceptionally(e);else network.complete(response(status,headers,v));});}
    }
    void respondError(int status,HttpHeaders headers,byte[] bytes,boolean closeFails) {
        var subscriber=handler.apply(info(status,headers));var once=new AtomicBoolean();subscriber.onSubscribe(new Flow.Subscription(){public void request(long n){if(once.compareAndSet(false,true)){subscriber.onNext(List.of(ByteBuffer.wrap(bytes)));subscriber.onComplete();}}public void cancel(){if(closeFails)throw new IllegalStateException("private-close");}});
        subscriber.getBody().whenComplete((v,e)->{if(e!=null)network.completeExceptionally(e);else network.complete(response(status,headers,v));});
    }
    static HttpResponse.ResponseInfo info(int code,HttpHeaders headers){return new HttpResponse.ResponseInfo(){public int statusCode(){return code;}public HttpHeaders headers(){return headers;}public HttpClient.Version version(){return HttpClient.Version.HTTP_1_1;}};}
    static <T>HttpResponse<T> response(int code,HttpHeaders headers,T body){var response=mock(HttpResponse.class);when(response.statusCode()).thenReturn(code);when(response.headers()).thenReturn(headers);when(response.body()).thenReturn(body);return response;}
    static HttpHeaders sseHeaders(){return HttpHeaders.of(Map.of("content-type",List.of("text/event-stream; charset=utf-8"),"x-request-id",List.of(ID)),(k,v)->true);}
    static InternalServiceAuthenticator auth(){return new InternalServiceAuthenticator("test-python-to-java",KEY);}
    static ExecutionGrantService.IssuedGrant grant(){return new ExecutionGrantService.IssuedGrant(GRANT,801L);}
    static AgentStreamRequestFactory.PreparedRequest prepared(Instant deadline) {
        deadline=deadline.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var execution=new AgentExecution();execution.setId(801L);execution.setConversationId(701L);execution.setMerchantId(1L);execution.setUserId(101L);execution.setRequestId(ID);execution.setStatus("RUNNING");execution.setExecutionSource("CHAT_API");execution.setDeadlineAt(deadline);
        var executions=mock(AgentExecutionMapper.class);var messages=mock(ChatMessageMapper.class);
        when(executions.findOwned(1L,101L,701L,801L)).thenReturn(execution);
        when(messages.findRole(1L,701L,801L,"USER")).thenReturn(new ChatMessage(1L,1L,701L,801L,1L,"USER","私密 question 中文😀\n","COMPLETE",null,null,null));
        when(messages.findHistoryRounds(any(),any(),any(),any(),any(),anyInt(),anyInt())).thenReturn(List.of());
        var identity=new ExecutionIdentity(1L,101L,new LoginSessionService.SessionIdentity("test:"+"a".repeat(64),"test",101L,1L,"MERCHANT_ADMIN"));
        return new AgentStreamRequestFactory(executions,messages,JSON).create(identity,new AgentFinishService.ExecutionScope(701L,801L,ID));
    }
    static void assertFailure(AgentStreamClient.Result result,AgentStreamClient.FailureKind kind){assertThat(result).isInstanceOfSatisfying(AgentStreamClient.Failure.class,f->assertThat(f.kind()).isEqualTo(kind));}
    static class FakeClock extends Clock {Instant value=NOW;void advance(Duration d){value=value.plus(d);}public Instant instant(){return value;}public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}}
    static class TrackingStream extends ByteArrayInputStream {final AtomicInteger reads=new AtomicInteger(),closes=new AtomicInteger();final boolean fail;TrackingStream(byte[] bytes,boolean fail){super(bytes);this.fail=fail;}@Override public synchronized int read(){reads.incrementAndGet();return super.read();}@Override public void close()throws IOException{closes.incrementAndGet();if(fail)throw new IOException("private-close");super.close();}}
    static class PublisherCapture implements Flow.Subscriber<ByteBuffer>{final ByteArrayOutputStream out=new ByteArrayOutputStream();Throwable failure;public void onSubscribe(Flow.Subscription s){s.request(Long.MAX_VALUE);}public void onNext(ByteBuffer value){byte[] b=new byte[value.remaining()];value.get(b);out.writeBytes(b);}public void onError(Throwable e){failure=e;}public void onComplete(){}byte[] bytes(){return out.toByteArray();}}
}
