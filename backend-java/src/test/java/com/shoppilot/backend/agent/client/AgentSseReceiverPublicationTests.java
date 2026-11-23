package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.agent.sse.B33WireFixture;
import com.shoppilot.backend.service.AgentResultEvidenceVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.shoppilot.backend.agent.client.AgentSseReceiverTests.*;
import static org.assertj.core.api.Assertions.*;

class AgentSseReceiverPublicationTests {
    @ParameterizedTest
    @ValueSource(strings = {"verified", "rejected", "missing", "trailing", "duplicate", "over-limit", "read"})
    void realTextIsNeverExposedToPublicOrPartialConsumers(String scenario) {
        var done = B33WireFixture.done().put("requestId", context().requestId()).put("seq", 3);
        String spoofed = "销售额 999999 元";
        var wire = new StringBuilder(B33WireFixture.wire("status", B33WireFixture.status(done).put("message", spoofed)))
                .append(B33WireFixture.wire("delta", B33WireFixture.header(done, 2).put("text", spoofed)));
        if (scenario.equals("over-limit")) {
            for (int i = 3; i <= 19; i++) wire.append(B33WireFixture.wire("delta", B33WireFixture.header(done, i)
                    .put("text", "x".repeat(4096))));
        } else if (!scenario.equals("missing") && !scenario.equals("read")) {
            wire.append(B33WireFixture.wire("done", done));
            if (scenario.equals("trailing")) wire.append(B33WireFixture.wire("delta", B33WireFixture.header(done, 4).put("text", "late")));
            if (scenario.equals("duplicate")) wire.append(B33WireFixture.wire("done", done.put("seq", 4)));
        }
        var input = new TraceInput(bytes(wire.toString()));
        input.failAtEof = scenario.equals("read");
        var verified = new AgentResultEvidenceVerifier.VerifiedCandidate(
                new com.shoppilot.backend.service.AgentFinishService.ExecutionScope(701L, 801L, context().requestId()),
                "Java 回执正文", java.util.List.of(), java.util.List.of());
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var receiver = new AgentSseReceiver(response(input), context(), (real, stopped) -> {
            calls.incrementAndGet();
            assertThat(real.quarantinedText()).isEqualTo(spoofed);
            if (scenario.equals("rejected")) throw new AgentResultEvidenceVerifier.EvidenceRejected();
            return Optional.of(verified);
        });
        var outcome = receiver.receive(event -> { throw new AssertionError("real event leaked"); });
        var published = receiver.protocolOutcome().orElseThrow();
        assertThat(calls.get()).isEqualTo(scenario.equals("verified") || scenario.equals("rejected") ? 1 : 0);
        assertThat(published.candidate()).isEqualTo(scenario.equals("verified") ? Optional.of(verified) : Optional.empty());
        assertThat(published.complete()).isEqualTo(scenario.equals("verified"));
        assertThat(published.partialAnswer()).isEmpty();
        assertThat(outcome.collector().partialAnswer()).isEmpty();
        assertThat(outcome.collector().lastStatus().orElseThrow().message()).doesNotContain(spoofed);
        assertThat(receiver.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
    }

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
