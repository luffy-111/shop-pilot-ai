package com.shoppilot.backend.controller;

import com.shoppilot.backend.service.AgentHttpDelivery;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ChatSseOutputTests {
    @ParameterizedTest @ValueSource(strings = {"write", "flush", "readiness"})
    void stopRequestDoesNotPretendThatAStalledOperationHasReturned(String blockedPhase) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var flushes = new AtomicInteger();
        var delivery = new AgentHttpDelivery();
        var output = new ServletOutputStream() {
            @Override public boolean isReady() {
                if (!blockedPhase.equals("readiness")) return true;
                entered.countDown();
                return false;
            }
            @Override public void setWriteListener(WriteListener listener) { }
            @Override public void write(int value) throws IOException {
                if (blockedPhase.equals("write")) hold();
            }
            @Override public void flush() throws IOException {
                flushes.incrementAndGet();
                if (blockedPhase.equals("flush")) hold();
            }
            private void hold() throws IOException {
                entered.countDown();
                try {
                    if (!release.await(8, TimeUnit.SECONDS)) throw new IOException("Fixture was not released");
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IOException(exception);
                }
            }
        };
        var transport = new ChatSseOutput(output, delivery);
        var write = new FutureTask<>(() -> {
            try {
                transport.send(new byte[]{1});
                return false;
            } catch (IOException stopped) {
                return true;
            }
        });
        Thread writer = new Thread(write);
        writer.start();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            delivery.outputFailed();
            if (!blockedPhase.equals("readiness")) assertThat(writer.isAlive()).isTrue();
            release.countDown();
            assertThat(write.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(flushes.get()).isEqualTo(blockedPhase.equals("flush") ? 1 : 0);
        } finally {
            release.countDown();
            writer.join(3000);
        }
    }
}
