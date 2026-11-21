package com.shoppilot.backend.service;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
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
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ChatSseAsyncTimeoutTests {
    @Test
    @Timeout(20)
    void containerTimeoutCompletesHttpButDoesNotReleaseAnOutstandingWriteScope(@TempDir Path base) throws Exception {
        var delivery = new AgentHttpDelivery();
        var timedOut = new AtomicInteger();
        var errors = new AtomicInteger();
        var readyWaitEnded = new CountDownLatch(1);
        var complete = new CountDownLatch(1);
        var leaveWriter = new CountDownLatch(1);
        var tomcat = new Tomcat();
        tomcat.setBaseDir(base.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        var context = tomcat.addContext("", base.toString());
        var servlet = Tomcat.addServlet(context, "timeout", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                var async = request.startAsync();
                async.setTimeout(250);
                async.addListener(new AsyncListener() {
                    @Override public void onStartAsync(AsyncEvent event) { }

                    @Override public void onTimeout(AsyncEvent event) {
                        timedOut.incrementAndGet();
                        delivery.outputFailed();
                    }

                    @Override public void onError(AsyncEvent event) {
                        errors.incrementAndGet();
                        delivery.outputFailed();
                    }

                    @Override public void onComplete(AsyncEvent event) {
                        delivery.servletCompleted();
                        complete.countDown();
                    }
                });
                async.start(() -> {
                    try {
                        delivery.beginWrite();
                        delivery.awaitWritePossible(delivery.writeSignal());
                    } catch (IOException closedOutput) {
                        readyWaitEnded.countDown();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        try {
                            // 独立控制写入阶段退出，验证容器结束不能替代该凭据。
                            leaveWriter.await();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        } finally {
                            delivery.writeScopeEnded();
                        }
                    }
                });
            }
        });
        servlet.setAsyncSupported(true);
        context.addServletMappingDecoded("/timeout", "timeout");
        var waiter = Executors.newSingleThreadExecutor();
        try (var client = new Socket()) {
            tomcat.start();
            client.connect(new InetSocketAddress("127.0.0.1", tomcat.getConnector().getLocalPort()), 3000);
            client.getOutputStream().write(("GET /timeout HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            assertThat(readyWaitEnded.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(complete.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(timedOut.get()).isEqualTo(1);
            assertThat(errors.get()).isZero();
            var released = waiter.submit(delivery::awaitHttpEnd);
            assertThat(delivery.detached()).isFalse();
            leaveWriter.countDown();
            released.get(3, TimeUnit.SECONDS);
            assertThat(delivery.detached()).isTrue();
        } finally {
            leaveWriter.countDown();
            waiter.shutdown();
            try { tomcat.stop(); } finally { tomcat.destroy(); }
            assertThat(waiter.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }
}
