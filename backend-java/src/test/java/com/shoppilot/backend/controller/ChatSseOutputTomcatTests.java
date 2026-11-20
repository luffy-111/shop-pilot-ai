package com.shoppilot.backend.controller;

import com.shoppilot.backend.service.AgentHttpDelivery;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class ChatSseOutputTomcatTests {
    @Test @Timeout(25)
    void realTomcatStalledSocketAllowsTheWriteOwnerToExitAndTerminateTheResponse(@TempDir Path base) throws Exception {
        var notReady = new CountDownLatch(1);
        var writerExited = new CountDownLatch(1);
        var containerCompleted = new CountDownLatch(1);
        var stopped = new AtomicBoolean();
        var delivery = new AgentHttpDelivery();
        var server = new Tomcat();
        server.setBaseDir(base.toString());
        server.setPort(0);
        server.getConnector().setProperty("address", "127.0.0.1");
        server.getConnector().setProperty("socket.txBufSize", "4096");
        var root = server.addContext("", base.toString());
        var servlet = Tomcat.addServlet(root, "sse", new HttpServlet() {
            @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                var async = request.startAsync();
                async.setTimeout(0);
                async.addListener(new AsyncListener() {
                    @Override public void onComplete(AsyncEvent event) {
                        delivery.servletCompleted();
                        containerCompleted.countDown();
                    }
                    @Override public void onStartAsync(AsyncEvent event) { }
                    @Override public void onTimeout(AsyncEvent event) { }
                    @Override public void onError(AsyncEvent event) { delivery.outputFailed(); }
                });
                response.setContentType("text/event-stream");
                var real = response.getOutputStream();
                var output = new ChatSseOutput(new ServletOutputStream() {
                    @Override public boolean isReady() {
                        boolean ready = real.isReady();
                        if (!ready) notReady.countDown();
                        return ready;
                    }
                    @Override public void setWriteListener(WriteListener listener) { real.setWriteListener(listener); }
                    @Override public void write(int value) throws IOException { real.write(value); }
                    @Override public void write(byte[] bytes) throws IOException { real.write(bytes); }
                    @Override public void flush() throws IOException { real.flush(); }
                }, delivery);
                var frame = ("data: " + "x".repeat(16_376) + "\n\n").getBytes(StandardCharsets.UTF_8);
                async.start(() -> {
                    try {
                        for (int index = 0; index < 512; index++) output.send(frame);
                    } catch (IOException expected) {
                        stopped.set(true);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    } finally {
                        writerExited.countDown();
                        delivery.writeScopeEnded();
                        async.complete();
                    }
                });
            }
        });
        servlet.setAsyncSupported(true);
        root.addServletMappingDecoded("/sse", "sse");
        try (var socket = new Socket()) {
            server.start();
            socket.setReceiveBufferSize(1024);
            socket.connect(new InetSocketAddress("127.0.0.1", server.getConnector().getLocalPort()), 3000);
            socket.setSoTimeout(4000);
            socket.getOutputStream().write(("GET /sse HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            assertThat(notReady.await(8, TimeUnit.SECONDS)).isTrue();
            delivery.outputFailed();
            assertThat(writerExited.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(stopped).isTrue();
            var response = socket.getInputStream();
            var buffer = new byte[8192];
            while (response.read(buffer) != -1) { /* 读取到实际 TCP EOF，防止把 complete 请求当成关闭证明。 */ }
            assertThat(containerCompleted.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            delivery.outputFailed();
            try { server.stop(); } finally { server.destroy(); }
        }
    }
}
