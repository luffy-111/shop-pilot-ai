package com.shoppilot.backend.controller;

import com.shoppilot.backend.service.AgentHttpDelivery;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;

import java.io.IOException;

/** 只有 Tomcat 报告输出就绪时才操作 Servlet 流。 */
final class ChatSseOutput implements ChatSseWriter.FrameOutput, WriteListener {
    private final ServletOutputStream output;
    private final AgentHttpDelivery delivery;

    ChatSseOutput(ServletOutputStream output, AgentHttpDelivery delivery) {
        this.output = output;
        this.delivery = delivery;
        output.setWriteListener(this);
    }

    @Override
    public void send(byte[] frame) throws IOException, InterruptedException {
        delivery.beginWrite();
        awaitReady();
        output.write(frame);
        awaitReady();
        output.flush();
        // 在途槽和计时段保留到容器确认此前的输出缓冲已可继续写入。
        awaitReady();
        delivery.written();
    }

    private void awaitReady() throws IOException, InterruptedException {
        while (true) {
            long signal = delivery.writeSignal();
            if (output.isReady()) {
                delivery.writeSignal();
                return;
            }
            delivery.awaitWritePossible(signal);
        }
    }

    @Override public void onWritePossible() { delivery.writePossible(); }
    @Override public void onError(Throwable failure) { delivery.outputFailed(); }
}
