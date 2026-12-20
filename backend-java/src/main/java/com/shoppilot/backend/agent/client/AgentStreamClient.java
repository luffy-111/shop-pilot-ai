package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.config.AgentClientConfig;
import com.shoppilot.backend.service.AgentStreamRequestFactory.PreparedRequest;
import com.shoppilot.backend.service.ExecutionGrantService.IssuedGrant;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.ProtocolException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/** 只负责 J01 HTTP 边界；每个 Call 独占响应资源，不解析 SSE 或修改执行终态。 */
public final class AgentStreamClient {
    private static final long HEADER_NANOS = Duration.ofSeconds(10).toNanos();
    public static final String SEMANTIC_PROFILE = "b3-4-semantic-v1";
    public static final String UNIFIED_PROFILE = "p11-unified-v1";
    private static final String PROFILE_HEADER = "X-ShopPilot-Internal-SSE";
    private final HttpClient http;
    private final URI target;
    private final InternalServiceAuthenticator authentication;
    private final Clock clock;
    private final AgentStreamErrorReader errors;
    private final LongSupplier monotonic;
    private final Waiter waiter;
    private final String semantic;

    public AgentStreamClient(HttpClient http, URI origin, InternalServiceAuthenticator authentication, Clock clock, AgentStreamErrorReader errors) {
        this(http, origin, authentication, clock, errors, false);
    }

    public AgentStreamClient(HttpClient http, URI origin, InternalServiceAuthenticator authentication, Clock clock,
            AgentStreamErrorReader errors, boolean semantic) {
        this(http, origin, authentication, clock, errors, semantic ? SEMANTIC_PROFILE : null);
    }

    public AgentStreamClient(HttpClient http, URI origin, InternalServiceAuthenticator authentication, Clock clock,
            AgentStreamErrorReader errors, String semantic) {
        this(http, origin, authentication, clock, errors, semantic, System::nanoTime,
                new Waiter() { public <T> T await(CompletableFuture<T> future, long nanos) throws Exception { return future.get(nanos, TimeUnit.NANOSECONDS); } });
    }

    AgentStreamClient(HttpClient http, URI origin, InternalServiceAuthenticator authentication, Clock clock,
            AgentStreamErrorReader errors, LongSupplier monotonic, Waiter waiter) {
        this(http, origin, authentication, clock, errors, null, monotonic, waiter);
    }

    private AgentStreamClient(HttpClient http, URI origin, InternalServiceAuthenticator authentication, Clock clock,
            AgentStreamErrorReader errors, String semantic, LongSupplier monotonic, Waiter waiter) {
        this.http = Objects.requireNonNull(http);
        this.target = AgentClientConfig.origin(origin.toString()).resolve("/internal/v1/agent/stream");
        this.authentication = authentication; this.clock = clock; this.errors = errors; this.monotonic = monotonic; this.waiter = waiter;
        this.semantic = semantic;
    }

    interface Waiter { <T> T await(CompletableFuture<T> future, long nanos) throws Exception; }

    public sealed interface Result permits StreamResponse, Failure, HeaderTimeout { }
    public enum FailureKind { REJECTED, DEADLINE_EXCEEDED, CONNECTION_FAILURE, READ_INTERRUPTED, HTTP_PROTOCOL_ERROR, INVALID_ERROR_ENVELOPE, LOCAL_REQUEST_ERROR, CANCELLED }
    /** 仅描述本次 Java HTTP 资源，不能作为 Python Worker 终止或执行名额释放的证明。 */
    public enum CleanupState { ACTIVE, UNCONFIRMED, CONFIRMED }
    public record Failure(FailureKind kind, AgentStreamErrorReader.Rejection rejection, CleanupState cleanup) implements Result { }
    /** 这是内部时间事实，不是业务错误码或 execution 终态。 */
    public record HeaderTimeout(CleanupState cleanup) implements Result { }

    public static final class StreamResponse implements Result, AutoCloseable {
        private final Call owner;
        private final InputStream body;
        private final AtomicBoolean closed = new AtomicBoolean();
        private StreamResponse(Call owner, InputStream raw) {
            this.owner = owner;
            body = new InputStream() {
                @Override public int read() throws IOException { byte[] one = new byte[1]; int count = read(one, 0, 1); return count < 0 ? -1 : one[0] & 255; }
                @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                    Objects.checkFromIndexSize(offset, length, bytes.length);
                    owner.beginRead();
                    try {
                        int count = raw.read(bytes, offset, length);
                        if (owner.stopping.get()) throw new IOException();
                        return count;
                    } catch (IOException ignored) { throw new IOException("Agent response read interrupted"); }
                    finally { owner.activeReads.decrementAndGet(); }
                }
                @Override public void close() throws IOException { StreamResponse.this.close(); }
            };
        }
        public InputStream body() { return body; }
        public boolean semantic() { return owner.semanticProfile != null; }
        public boolean unified() { return UNIFIED_PROFILE.equals(owner.semanticProfile); }
        public boolean context() { return com.shoppilot.backend.dto.TurnRequest.PROFILE.equals(owner.semanticProfile); }
        public CleanupState cleanup() { return owner.cleanup(); }
        @Override public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) return;
            owner.closeResponse();
            if (owner.closeFailed) throw new IOException("Agent response cleanup unconfirmed");
        }
        @Override public String toString() { return "StreamResponse[raw stream, cleanup=" + cleanup() + "]"; }
    }

    // 仅为 BodyHandler 内部传递载体，错误正文取走后不再保存在响应 Future 中。
    sealed interface WireBody permits StreamBody, ErrorBody { }
    record StreamBody(InputStream stream) implements WireBody { @Override public String toString() { return "StreamBody[redacted]"; } }
    private record ErrorBody(AgentStreamErrorReader.ErrorBytes bytes) implements WireBody { }
    private record Headers(HttpResponse.ResponseInfo info, Instant arrived, long nanos) { }

    public Call newCall(PreparedRequest prepared, IssuedGrant grant) { return new Call(prepared, grant, false); }

    public Call newCall(PreparedRequest prepared, IssuedGrant grant, boolean realValidation) {
        return new Call(prepared, grant, realValidation);
    }

    public final class Call {
        private final AtomicBoolean opened = new AtomicBoolean(), stopping = new AtomicBoolean();
        private final AtomicInteger subscriptions = new AtomicInteger();
        private final AtomicInteger activeReads = new AtomicInteger();
        private final CompletableFuture<Headers> headers = new CompletableFuture<>();
        private PreparedRequest prepared;
        private IssuedGrant grant;
        private final boolean realValidation;
        private final String semanticProfile;
        private volatile CompletableFuture<HttpResponse<WireBody>> network;
        private volatile Instant deadline;
        private volatile long dispatchedAt;
        private volatile boolean cancelled, dispatched, definiteNoConnection, closeFailed;
        private InputStream stream;
        private AgentStreamErrorReader.BoundedBody errorBody;
        private boolean closeStarted, resourceClosed, bodyStarted;

        private Call(PreparedRequest prepared, IssuedGrant grant, boolean realValidation) {
            this.prepared = prepared; this.grant = grant; this.realValidation = realValidation;
            this.semanticProfile = realValidation && prepared != null && prepared.context()
                    ? com.shoppilot.backend.dto.TurnRequest.PROFILE : realValidation ? semantic : null;
        }

        public Result open() {
            if (!opened.compareAndSet(false, true)) return new Failure(FailureKind.LOCAL_REQUEST_ERROR, null, cleanup());
            try {
                if (cancelled) return fail(FailureKind.CANCELLED, null);
                if (prepared == null || grant == null || grant.executionId() == null
                        || !grant.executionId().toString().equals(prepared.request().executionId())) return fail(FailureKind.LOCAL_REQUEST_ERROR, null);
                String requestId = prepared.requestId();
                deadline = Instant.parse(prepared.request().deadlineAt());
                byte[] bytes = prepared.body();
                if (bytes.length > 1024 * 1024 || bytes.length == 0 || grant.raw() == null || !grant.raw().matches("[A-Za-z0-9_-]{43}")) {
                    return fail(FailureKind.LOCAL_REQUEST_ERROR, null);
                }
                if (!clock.instant().isBefore(deadline)) return fail(FailureKind.DEADLINE_EXCEEDED, null);
                var builder = HttpRequest.newBuilder(target).version(HttpClient.Version.HTTP_1_1)
                        .header("Content-Type", "application/json; charset=utf-8").header("Accept", "text/event-stream")
                        .header("X-Service-Key", authentication.outgoingCredential()).header("X-Execution-Grant", grant.raw())
                        .header("X-ShopPilot-Worker-Mode", realValidation ? "real" : "mock")
                        .header("X-Request-ID", requestId);
                if (semanticProfile != null) builder.header(PROFILE_HEADER, semanticProfile);
                var request = builder.POST(new SingleBody(bytes, subscriptions)).build();
                synchronized (this) {
                    if (cancelled) return fail(FailureKind.CANCELLED, null);
                    dispatched = true; dispatchedAt = monotonic.getAsLong();
                }
                network = http.sendAsync(request, this::bodyHandler);
                network.whenComplete((response, error) -> {
                    if (response != null && response.body() instanceof StreamBody value) register(value.stream());
                    if (error != null) headers.completeExceptionally(error);
                });
                if (stopping.get()) cancelNetwork();
                var received = await(headers, true);
                if (!received.arrived().isBefore(deadline) || !clock.instant().isBefore(deadline)) return fail(FailureKind.DEADLINE_EXCEEDED, null);
                if (received.nanos() - dispatchedAt >= HEADER_NANOS) return timeout();
                int status = received.info().statusCode();
                if (status == 200) {
                    try {
                        var profile = received.info().headers().allValues(PROFILE_HEADER);
                        var expected = realValidation ? java.util.List.of(semanticProfile != null ? semanticProfile : "b3-3")
                                : java.util.List.of();
                        if (!AgentStreamErrorReader.mediaType(received.info().headers(), "text/event-stream")
                                || !profile.equals(expected)
                                || !AgentStreamErrorReader.requestId(received.info().headers()).equals(requestId)) return fail(FailureKind.HTTP_PROTOCOL_ERROR, null);
                    } catch (AgentStreamErrorReader.InvalidEnvelope ignored) { return fail(FailureKind.HTTP_PROTOCOL_ERROR, null); }
                    var response = await(network, false);
                    if (!(response.body() instanceof StreamBody body)) return fail(FailureKind.HTTP_PROTOCOL_ERROR, null);
                    synchronized (this) {
                        if (cancelled) return fail(FailureKind.CANCELLED, null);
                        if (!clock.instant().isBefore(deadline)) return fail(FailureKind.DEADLINE_EXCEEDED, null);
                        return new StreamResponse(this, body.stream());
                    }
                }
                try { AgentStreamErrorReader.validateHeaders(status, received.info().headers()); }
                catch (AgentStreamErrorReader.InvalidEnvelope ignored) { return fail(FailureKind.HTTP_PROTOCOL_ERROR, null); }
                errorBody.start();
                var response = await(network, false);
                if (!clock.instant().isBefore(deadline)) return fail(FailureKind.DEADLINE_EXCEEDED, null);
                if (!(response.body() instanceof ErrorBody body)) return fail(FailureKind.HTTP_PROTOCOL_ERROR, null);
                var rejection = errors.read(status, received.info().headers(), body.bytes().take());
                return fail(FailureKind.REJECTED, rejection);
            } catch (DeadlineReached ignored) { return fail(FailureKind.DEADLINE_EXCEEDED, null); }
            catch (HeaderExpired ignored) { return timeout(); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); cancel(); return fail(FailureKind.CANCELLED, null); }
            catch (Exception exception) {
                Throwable cause = unwrap(exception);
                if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) definiteNoConnection = true;
                FailureKind kind = cancelled || cause instanceof CancellationException ? FailureKind.CANCELLED
                        : deadline != null && !clock.instant().isBefore(deadline) ? FailureKind.DEADLINE_EXCEEDED
                        : cause instanceof AgentStreamErrorReader.InvalidEnvelope ? FailureKind.INVALID_ERROR_ENVELOPE
                        : definiteNoConnection ? FailureKind.CONNECTION_FAILURE
                        : cause instanceof ProtocolException ? FailureKind.HTTP_PROTOCOL_ERROR
                        : cause instanceof IOException || cause instanceof AgentStreamErrorReader.ReadInterrupted ? FailureKind.READ_INTERRUPTED : FailureKind.LOCAL_REQUEST_ERROR;
                return fail(kind, null);
            } finally { prepared = null; grant = null; }
        }

        private HttpResponse.BodySubscriber<WireBody> bodyHandler(HttpResponse.ResponseInfo info) {
            synchronized (this) {
                // 与 cleanup 互斥。异常结束且未接管响应体时，迟到回调不得再创建流。
                if (failedBeforeBody()) throw new CancellationException();
                bodyStarted = true;
            }
            HttpResponse.BodySubscriber<WireBody> subscriber;
            if (info.statusCode() == 200) {
                var raw = HttpResponse.BodySubscribers.ofInputStream();
                raw.getBody().thenAccept(this::register);
                subscriber = HttpResponse.BodySubscribers.mapping(raw, StreamBody::new);
            } else {
                var raw = new AgentStreamErrorReader.BoundedBody();
                synchronized (this) { errorBody = raw; }
                if (stopping.get()) closeKnown();
                subscriber = HttpResponse.BodySubscribers.mapping(raw, ErrorBody::new);
            }
            headers.complete(new Headers(info, clock.instant(), monotonic.getAsLong()));
            return subscriber;
        }

        /** Header 与正文使用不同等待边界；不创建额外线程池或定时队列。 */
        private <T> T await(CompletableFuture<T> future, boolean waitingHeaders) throws Exception {
            while (true) {
                if (cancelled) throw new CancellationException();
                long remaining = Duration.between(clock.instant(), deadline).toNanos();
                if (remaining <= 0) throw new DeadlineReached();
                if (waitingHeaders) {
                    long headerRemaining = HEADER_NANOS - (monotonic.getAsLong() - dispatchedAt);
                    if (headerRemaining <= 0 && !future.isDone()) throw new HeaderExpired();
                    remaining = Math.min(remaining, Math.max(1, headerRemaining));
                }
                try { return waiter.await(future, remaining); }
                catch (TimeoutException ignored) { /* 重新读取权威 Clock，不延长原始期限或重置派发时刻。 */ }
            }
        }

        private void register(InputStream value) {
            synchronized (this) { stream = value; }
            if (stopping.get()) closeKnown();
        }

        private Result timeout() { stop(); return new HeaderTimeout(cleanup()); }
        private Failure fail(FailureKind kind, AgentStreamErrorReader.Rejection rejection) { stop(); return new Failure(kind, rejection, cleanup()); }
        private void stop() {
            stopping.set(true);
            closeKnown();
            cancelNetwork();
        }
        private void cancelNetwork() {
            var active = network;
            try { if (active != null && !active.isDone()) active.cancel(true); }
            catch (RuntimeException ignored) { closeFailed = true; }
        }
        public void cancel() {
            synchronized (this) {
                cancelled = true; stopping.set(true);
                if (!opened.get()) { prepared = null; grant = null; }
            }
            headers.completeExceptionally(new CancellationException());
            stop();
        }
        private void closeResponse() { stopping.set(true); closeKnown(); }
        private synchronized void beginRead() throws IOException {
            if (stopping.get()) throw new IOException("Agent response locally closed");
            activeReads.incrementAndGet();
        }
        private void closeKnown() {
            AutoCloseable resource;
            synchronized (this) {
                resource = stream != null ? stream : errorBody;
                if (resource == null || closeStarted) return;
                closeStarted = true;
            }
            try { resource.close(); synchronized (this) { resourceClosed = true; } }
            catch (Exception ignored) { closeFailed = true; }
        }
        private boolean failedBeforeBody() {
            return !bodyStarted && stopping.get() && network != null && network.isCompletedExceptionally();
        }
        public synchronized CleanupState cleanup() {
            if (closeFailed || stopping.get() && activeReads.get() != 0) return CleanupState.UNCONFIRMED;
            if (resourceClosed) return errorBody == null || errorBody.cleanupConfirmed() ? CleanupState.CONFIRMED : CleanupState.UNCONFIRMED;
            if (!dispatched || definiteNoConnection || failedBeforeBody()) return CleanupState.CONFIRMED;
            return stopping.get() ? CleanupState.UNCONFIRMED : CleanupState.ACTIVE;
        }
        int bodySubscriptions() { return subscriptions.get(); }
        @Override public String toString() { return "AgentStreamCall[cleanup=" + cleanup() + "]"; }
    }

    private static Throwable unwrap(Throwable error) {
        while ((error instanceof ExecutionException || error instanceof CompletionException) && error.getCause() != null) error = error.getCause();
        return error;
    }
    private static final class DeadlineReached extends Exception { }
    private static final class HeaderExpired extends Exception { }

    /** 禁止 JDK 内部再次订阅并重放同一实体，即使将来客户端内部行为发生变化。 */
    private static final class SingleBody implements HttpRequest.BodyPublisher {
        private final HttpRequest.BodyPublisher body;
        private final AtomicBoolean published = new AtomicBoolean();
        private final AtomicInteger subscriptions;
        SingleBody(byte[] bytes, AtomicInteger subscriptions) { body = HttpRequest.BodyPublishers.ofByteArray(bytes); this.subscriptions = subscriptions; }
        @Override public long contentLength() { return body.contentLength(); }
        @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            subscriptions.incrementAndGet();
            if (published.compareAndSet(false, true)) { body.subscribe(subscriber); }
            else {
                subscriber.onSubscribe(new Flow.Subscription() { public void request(long ignored) { } public void cancel() { } });
                subscriber.onError(new IllegalStateException("Agent request body cannot be replayed"));
            }
        }
    }
}
