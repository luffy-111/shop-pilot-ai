package com.shoppilot.backend.agent.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.shoppilot.backend.agent.client.AgentSseReceiverTests.*;
import static org.assertj.core.api.Assertions.*;

class AgentSseReceiverPublicationTests {
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void completeEvidenceIsPublishedBeforeBlockingCloseAndSurvivesItsFailure(boolean closeFails) throws Exception {
        var closing = new CountDownLatch(1); var release = new CountDownLatch(1);
        var input = new TraceInput(bytes(success(false, "\n"))) {
            @Override public void close() throws IOException { closing.countDown(); await(release); super.close(); }
        };
        input.failClose = closeFails;
        var receiver = receiver(input); var result = new FutureTask<>(receiver::receive); var thread = new Thread(result);
        thread.start();
        try {
            assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
            var published = receiver.protocolOutcome().orElseThrow();
            assertThat(published.complete()).isTrue();
            assertThat(published.naturalEof()).isTrue(); assertThat(published.decoderEnded()).isTrue();
            assertThat(published.collectorEnded()).isTrue(); assertThat(published.fault()).isNull();
            assertThat(published.collector().result()).containsSame(published.result().orElseThrow());
            assertThat(published.partialAnswer().orElseThrow().text()).isEqualTo(ANSWER);
            assertThat(result.isDone()).isFalse(); assertThat(thread.isAlive()).isTrue();
            assertThat(receiver.progress().processingFinished()).isFalse();
            assertThat(receiver.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
            receiver.stop();
            assertThat(receiver.protocolOutcome()).containsSame(published);
        } finally { release.countDown(); thread.join(5000); }
        assertThat(thread.isAlive()).isFalse();
        var complete = (AgentSseReceiver.Complete) result.get();
        assertThat(complete.collector()).isSameAs(receiver.protocolOutcome().orElseThrow().collector());
        assertThat(receiver.cleanup()).isEqualTo(closeFails ? AgentStreamClient.CleanupState.UNCONFIRMED : AgentStreamClient.CleanupState.CONFIRMED);
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "tail", "read"})
    void incompleteSnapshotIsSafeBeforeCleanupWithoutPretendingThatAllEofChecksPassed(String kind) throws Exception {
        var closing = new CountDownLatch(1); var release = new CountDownLatch(1);
        String stream = prefix("\n") + (kind.equals("tail") ? "event: done\ndata: {}" : "");
        var input = new TraceInput(bytes(stream)) {
            @Override public void close() throws IOException { closing.countDown(); await(release); super.close(); }
        };
        input.failAtEof = kind.equals("read");
        var receiver = receiver(input); var result = new FutureTask<>(receiver::receive); var thread = new Thread(result);
        thread.start();
        try {
            assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
            var published = receiver.protocolOutcome().orElseThrow();
            assertThat(published.complete()).isFalse(); assertThat(published.result()).isEmpty();
            assertThat(published.partialAnswer().orElseThrow().text()).isEqualTo("可信前缀😀");
            assertThat(published.naturalEof()).isEqualTo(!kind.equals("read"));
            assertThat(published.decoderEnded()).isEqualTo(kind.equals("missing"));
            assertThat(published.collectorEnded()).isFalse(); assertThat(result.isDone()).isFalse();
            receiver.stop(); assertThat(receiver.protocolOutcome()).containsSame(published);
        } finally { release.countDown(); thread.join(5000); }
        assertThat(thread.isAlive()).isFalse(); assertThat(result.get()).isInstanceOf(AgentSseReceiver.Incomplete.class);
    }

    @Test void stopCannotPublishOrExposeACollectorWhileItsReadTaskIsStillConsuming() throws Exception {
        var reading = new CountDownLatch(1); var release = new CountDownLatch(1);
        var input = new TraceInput(new byte[0]) {
            @Override public int read(byte[] b, int o, int n) throws IOException { reading.countDown(); await(release); return -1; }
        };
        var receiver = receiver(input); var result = new FutureTask<>(receiver::receive); var thread = new Thread(result);
        assertThat(receiver.protocolOutcome()).isEmpty(); thread.start();
        try {
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue(); receiver.stop();
            assertThat(receiver.protocolOutcome()).isEmpty(); assertThat(result.isDone()).isFalse();
            assertThat(receiver.cleanup()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
        } finally { release.countDown(); thread.join(5000); }
        assertThat(thread.isAlive()).isFalse(); result.get();
        var published = receiver.protocolOutcome().orElseThrow();
        assertThat(published.complete()).isFalse(); assertThat(published.naturalEof()).isFalse();
        assertThat(published.fault()).isEqualTo(AgentSseReceiver.Fault.STOPPED);
        assertThat(published.partialAnswer()).isEmpty();
    }
}
