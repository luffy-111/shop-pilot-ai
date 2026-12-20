package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.client.AgentStreamErrorReader;
import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.config.AgentClientConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionRuntimeTcpTests {
    @org.junit.jupiter.api.Test
    void workerExitsAfterPostBeforeHeadersReleasesLocalResourcesWithoutInventingFinish() throws Exception {
        var f = new RuntimeFixture();
        try (var peer = new Peer(null, false)) {
            String origin = "http://127.0.0.1:" + peer.listener.getLocalPort();
            var client = new AgentStreamClient(new AgentClientConfig().agentHttpClient(origin), URI.create(origin),
                    new InternalServiceAuthenticator("unit-incoming", "unit-outgoing"), f.clock,
                    new AgentStreamErrorReader(JsonMapper.builder().build()));
            var runtime = new AgentExecutionRuntime(f.executions, f.factory, client, f.finishes, f.clock,
                    f.ownership, System::nanoTime, java.util.concurrent.locks.LockSupport::parkNanos);
            try {
                runtime.start();
                var handle = runtime.begin(f.identity, f.command(1)).handle();
                RuntimeFixture.until(() -> handle.view().openingFailure() != null);
                RuntimeFixture.until(() -> runtime.counts().active() == 0);
                assertThat(handle.view().http()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
                assertThat(peer.posts).hasValue(1);
                verifyNoInteractions(f.finishes);
            } finally { runtime.stop(); }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void realHttpResponseIsEitherFinishedAtNaturalEofOrWokenAtOriginalDeadline(boolean blocked) throws Exception {
        var f = new RuntimeFixture();
        try (var peer = new Peer(f.stream(1), blocked)) {
            String origin = "http://127.0.0.1:" + peer.listener.getLocalPort();
            var client = new AgentStreamClient(new AgentClientConfig().agentHttpClient(origin), URI.create(origin),
                    new InternalServiceAuthenticator("unit-incoming", "unit-outgoing"), f.clock, new AgentStreamErrorReader(JsonMapper.builder().build()));
            var runtime = new AgentExecutionRuntime(f.executions, f.factory, client, f.finishes, f.clock);
            try {
                runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle();
                assertThat(peer.headersSent.await(5, TimeUnit.SECONDS)).isTrue();
                if (blocked) {
                    RuntimeFixture.until(AgentExecutionRuntimeTcpTests::nativeReadIsBlocked);
                    f.time.set(f.now.plusSeconds(180)); runtime.scan();
                }
                RuntimeFixture.until(() -> runtime.counts().active() == 0);
                assertThat(handle.view().http()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
                assertThat(handle.view().decision().persistenceOutcome()).isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.COMMITTED);
                if (blocked) {
                    verify(f.finishes).convergeFailure(any(), eq(AgentFinishService.FailureReason.TIMEOUT), isNull());
                    verify(f.finishes, never()).finishCollected(any(), any(), any());
                } else {
                    var collected = org.mockito.ArgumentCaptor.forClass(com.shoppilot.backend.agent.sse.ResultCollector.class);
                    verify(f.finishes).finishCollected(eq(f.identity), any(), collected.capture());
                    assertThat(collected.getValue().result().orElseThrow().answer().orElseThrow().text()).isEqualTo("可信中文😀");
                }
                assertThat(peer.posts).hasValue(1);
            } finally { runtime.stop(); }
        }
    }

    private static boolean nativeReadIsBlocked() {
        return Thread.getAllStackTraces().entrySet().stream().anyMatch(entry -> entry.getKey().getName().startsWith("agent-io-")
                && Arrays.stream(entry.getValue()).anyMatch(frame -> frame.getClassName().contains("ResponseSubscribers$HttpResponseInputStream") && frame.getMethodName().equals("current")));
    }
    private static final class Peer implements AutoCloseable {
        final ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final CountDownLatch headersSent = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicInteger posts = new AtomicInteger(); final Thread worker;
        volatile Socket active; volatile IOException failure;
        Peer(String body, boolean blocked) throws IOException {
            worker = new Thread(() -> {
                try (var socket = listener.accept()) {
                    active = socket; socket.setSoTimeout(10000); var input = new BufferedInputStream(socket.getInputStream());
                    if (!line(input).equals("POST /internal/v1/agent/stream HTTP/1.1")) throw new IOException("Wrong loopback method");
                    int length = -1; String header;
                    while (!(header = line(input)).isEmpty()) if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(header.substring(15).strip());
                    if (length < 0 || length > 1048576 || input.readNBytes(length).length != length) throw new IOException("Wrong loopback entity");
                    posts.incrementAndGet();
                    if (body == null) return; // 收到完整请求后退出，不返回响应头。
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    String size = blocked ? "Transfer-Encoding: chunked" : "Content-Length: " + bytes.length;
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nX-Request-ID: " + RuntimeFixture.ID + "\r\n" + size + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    if (!blocked) socket.getOutputStream().write(bytes);
                    socket.getOutputStream().flush(); headersSent.countDown();
                    if (blocked) RuntimeFixture.await(release);
                } catch (IOException exception) { if (!listener.isClosed()) failure = exception; }
            }, "runtime-loopback-peer"); worker.start();
        }
        @Override public void close() throws Exception {
            release.countDown(); listener.close(); if (active != null) active.close(); worker.join(5000);
            assertThat(worker.isAlive()).isFalse(); assertThat(failure).isNull();
        }
    }
    private static String line(InputStream input) throws IOException {
        var bytes = new ByteArrayOutputStream(); int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') return bytes.toString(StandardCharsets.US_ASCII).stripTrailing();
            if (bytes.size() == 8192) throw new IOException("Oversized test header"); bytes.write(value);
        }
        throw new EOFException();
    }
}
