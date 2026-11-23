package com.shoppilot.backend.persistence;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.client.AgentSseReceiver;
import com.shoppilot.backend.agent.client.AgentStreamErrorReader;
import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.service.AgentExecutionCoordinator;
import com.shoppilot.backend.service.AgentExecutionService.StartResult;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentResultEvidenceVerifier;
import com.shoppilot.backend.service.AgentStreamRequestFactory;
import com.shoppilot.backend.service.AnalyticsService;
import com.shoppilot.backend.service.B33IsolatedCoordinator;
import com.shoppilot.backend.service.ExecutionGrantService;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.shoppilot.backend.service.AgentExecutionCoordinator.SelectedPath.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class)
@Import(B33CrossLanguageIT.EvidenceFaultConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class B33CrossLanguageIT extends ExecutionFixture {
    private static final String START = "2026-11-01T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final String QUESTION = "请统计 2026 年 11 月 2 日至 3 日的销售额。";
    private static final String P01 = "/internal/v1/agent/context";
    private static final String P02 = "/internal/v1/tools/sales-summary";
    private static final StatisticsQuery RANGE = new StatisticsQuery(Instant.parse(START), Instant.parse(END));
    private enum FinishCase { NONE, COMMIT, RACE, DETACHED, CANCELLED, MISSING, ARGUMENTS, CALL_ID, SEQUENCE,
        PENDING, UNKNOWN, FAILED, TIMEOUT, SCOPE, EXPIRED }
    @LocalServerPort int javaPort;
    @Value("${execution.service.incoming-key}") String incoming;
    @Value("${execution.service.outgoing-key}") String outgoing;
    @Value("${execution.agent.runtime.enabled}") boolean runtimeEnabled;
    @Value("${execution.recovery.enabled}") boolean recoveryEnabled;
    @Autowired AgentStreamRequestFactory requests;
    @Autowired AgentResultEvidenceVerifier verifier;
    @Autowired HttpClient agentHttpClient;
    @Autowired InternalServiceAuthenticator internal;
    @Autowired EvidenceProbe evidenceProbe;
    @MockitoSpyBean AnalyticsService analytics;
    @MockitoSpyBean AgentFinishService finishes;

    private final Map<Long, Long> orders = new LinkedHashMap<>();
    private boolean childShutdownConfirmed = true;
    private B33IsolatedCoordinator javaIo;
    private boolean javaIoStarted;

    @Override @BeforeEach void fixtures() {
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).isEqualTo("8.0.46");
        assertThat(jdbc.queryForList("""
                SELECT INDEX_NAME FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_tool_receipt' AND NON_UNIQUE=0 AND SEQ_IN_INDEX=1
                """, String.class)).containsExactlyInAnyOrder("PRIMARY", "uk_tool_receipt_call", "uk_tool_receipt_seq");
        assertThat(runtimeEnabled || recoveryEnabled).isFalse();
        super.fixtures();
    }

    @Override @AfterEach void cleanup() {
        if (!childShutdownConfirmed || javaIoStarted && (javaIo == null || !javaIo.ioClosed())) {
            throw new AssertionError("Java I/O 或 Python 进程未获正常关闭证据；保留夹具 " + ownedExecutions.keySet());
        }
        if (baseline == null || !resources.canClean("B3-3 Part 3 fixtures")) return;
        if (resources.attempt("复核本轮清理目标", () -> verifyDatabaseTarget(dataSource, jdbc))) {
            orders.forEach((id, owner) -> resources.attempt("删除本轮测试订单", () ->
                    assertThat(jdbc.update("DELETE FROM orders WHERE id=? AND merchant_id=?", id, owner)).isEqualTo(1)));
            ownedExecutions.forEach((id, owner) -> resources.attempt("删除本轮执行的回执", () -> jdbc.update("""
                    DELETE r FROM agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id
                    WHERE e.id=? AND e.conversation_id=? AND e.merchant_id=? AND e.user_id=?
                    """, id, owner, merchant, user)));
        }
        super.cleanup();
    }

    @Override Map<String, Long> counts() {
        var result = super.counts();
        result.put("agent_tool_receipt", jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt", Long.class));
        return result;
    }

    @Test @Timeout(65)
    void realCompleteSalesSummary() throws Exception {
        authenticJavaPythonJavaChain("sales");
    }

    @Test @Timeout(65)
    void rejectsUnverifiedText() throws Exception {
        authenticJavaPythonJavaChain("unsafe");
    }

    @Test @Timeout(65)
    void stopsAfterToolThenInterruptedStream() throws Exception {
        authenticJavaPythonJavaChain("interrupt");
    }

    @Test @Timeout(65)
    void stopsAfterCancellationBeforeDone() throws Exception {
        authenticJavaPythonJavaChain("done-cancel");
    }

    @Test @Timeout(65)
    void stopsAfterEvidenceReadyThenExpired() throws Exception {
        authenticJavaPythonJavaChain("ready-expired");
    }

    @Test @Timeout(65)
    void stopsAfterRealMysqlEvidenceTimeout() throws Exception {
        authenticJavaPythonJavaChain("db-timeout");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sales", "multi", "no-tool"})
    @Timeout(65)
    void publishesJavaAnswerOnlyAfterFinish(String scenario) throws Exception {
        runChain(scenario, FinishCase.COMMIT);
    }

    @ParameterizedTest
    @EnumSource(value = FinishCase.class,
            names = {"MISSING", "ARGUMENTS", "CALL_ID", "SEQUENCE", "PENDING", "UNKNOWN", "FAILED"})
    @Timeout(65)
    void rejectsReceiptDriftAfterInitialVerification(FinishCase changed) throws Exception {
        runChain("sales", changed);
    }

    @Test @Timeout(65)
    void concurrentAndRepeatedFinishWriteOnlyOneMessage() throws Exception {
        runChain("sales", FinishCase.RACE);
    }

    @Test @Timeout(65)
    void detachedClientCannotReceiveCommittedAnswer() throws Exception {
        runChain("sales", FinishCase.DETACHED);
    }

    @Test @Timeout(65)
    void trustedCancellationBeforeDoneCannotCommitAnswer() throws Exception {
        runChain("done-cancel", FinishCase.CANCELLED);
    }

    @Test @Timeout(65)
    void timeoutDuringSecondReceiptReadCannotPublishOrAdvanceSequence() throws Exception {
        runChain("sales", FinishCase.TIMEOUT);
    }

    @Test @Timeout(65)
    void finishRejectsAnotherMerchantUserOrConversation() throws Exception {
        runChain("sales", FinishCase.SCOPE);
    }

    @Test @Timeout(65)
    void expiredExecutionCannotPublishAnAlreadyVerifiedCandidate() throws Exception {
        runChain("sales", FinishCase.EXPIRED);
    }

    @Test @Timeout(65)
    void closesIdlePythonPeerWithoutJ01() throws Exception {
        try (var python = new PythonPeer("sales")) {
            assertNoJ01(python.finish());
        }
    }

    @Test @Timeout(65)
    void closesPythonPeerAfterJavaFailsBeforeDispatch() throws Exception {
        var run = start("b33-pre-dispatch", QUESTION);
        var time = new TestClock(clock);
        time.now.set(run.execution().getDeadlineAt());
        try (var python = new PythonPeer("sales")) {
            try (var session = openIo(python, run, time)) {
                assertThat(session.awaitOpen()).isEqualTo(new AgentStreamClient.Failure(
                        AgentStreamClient.FailureKind.DEADLINE_EXCEEDED, null, AgentStreamClient.CleanupState.CONFIRMED));
                assertThat(session.coordinator.snapshot().stage()).isEqualTo(AgentExecutionCoordinator.Stage.PRE_STREAM_FAILED);
            }
            assertNoJ01(python.finish());
        }
        verifyNoInteractions(analytics, finishes);
    }

    private static void assertNoJ01(JsonNode report) {
        for (String field : List.of("j01", "model_calls", "reservation", "running", "wire_done", "done_ack", "abandoned")) {
            assertThat(report.path(field).asInt(-1)).isZero();
        }
        assertThat(report.path("java_http").size()).isZero();
        assertThat(report.path("closed").size()).isZero();
        assertThat(report.path("grant_digest").isNull()).isTrue();
    }

    private B33IsolatedCoordinator openIo(PythonPeer python, StartResult run, Clock time) {
        var client = new AgentStreamClient(agentHttpClient, python.origin, internal, time, new AgentStreamErrorReader(json));
        javaIoStarted = true;
        javaIo = new B33IsolatedCoordinator(identity, run, requests, client, finishes, time, verifier);
        return javaIo;
    }

    @ParameterizedTest
    @ValueSource(strings = {"multi", "no-tool", "omitted", "extra", "seq", "args",
            "binding", "pending", "unknown", "deadline-eof", "cancel-proof"})
    @Timeout(value = 65)
    void authenticJavaPythonJavaChain(String scenario) throws Exception {
        runChain(scenario, FinishCase.NONE);
    }

    private void runChain(String scenario, FinishCase finishCase) throws Exception {
        int toolCount = Set.of("no-tool", "unsafe").contains(scenario) ? 0
                : Set.of("multi", "omitted").contains(scenario) ? 2 : 1;
        if (toolCount != 0) order(merchant, START, "12.50");
        if (scenario.equals("sales")) {
            order(merchant, END, "70.00");
            order(createActor(true).merchantId, START, "101.00");
        }
        var run = start("b33-" + scenario, toolCount == 0 ? "你好" : QUESTION);
        var row = run.execution();
        long execution = row.getId();
        long messageSeq = conversations.findOwnedById(merchant, user, conversation).getNextMessageSeq();
        var proof = new EvidenceObservation(scenario, execution, finishCase);
        evidenceProbe.observation = proof;
        var time = new TestClock(clock);
        AgentExecutionCoordinator.Snapshot decision;
        try (var python = new PythonPeer(scenario)) {
            try (var session = openIo(python, run, time)) {
                var coordinator = session.coordinator;
                try {
                    switch (scenario) {
                        case "multi" -> {
                            python.control("wait/multi");
                            assertThat(receipts(execution)).hasSize(1);
                            order(merchant, START, "20.25");
                            python.control("release/multi");
                        }
                        case "pending", "unknown", "done-cancel" -> {
                            python.control("wait/done");
                            assertThat(receipts(execution)).singleElement().satisfies(receipt ->
                                    assertThat(receipt.get("tool_status")).isEqualTo("SUCCEEDED"));
                            if (scenario.equals("done-cancel")) {
                                assertThat(coordinator.cancelHandle().request()).isEqualTo(TRUSTED_CANCEL_CONVERGENCE);
                            } else {
                                changeOwnedReceiptForTest(execution, scenario);
                            }
                            python.control("release/done");
                        }
                        case "deadline-eof" -> {
                            python.control("wait/eof");
                            time.now.set(row.getDeadlineAt());
                            assertThat(coordinator.deadlineSignal()).isEqualTo(TIMEOUT_CONVERGENCE);
                            python.control("release/eof");
                        }
                        case "cancel-proof", "ready-expired" -> {
                            assertThat(proof.resultReady.await(12, TimeUnit.SECONDS)).isTrue();
                            assertThat(coordinator.protocolOutcome()).isEmpty();
                            assertThat(session.delivery.next(0).event()).isNull();
                            if (scenario.equals("cancel-proof")) {
                                assertThat(coordinator.cancelHandle().request()).isEqualTo(TRUSTED_CANCEL_CONVERGENCE);
                            } else {
                                time.now.set(row.getDeadlineAt());
                            }
                            proof.release.countDown();
                        }
                        default -> { }
                    }
                    var outcome = session.awaitRead();
                    var protocol = coordinator.protocolOutcome().orElseThrow();
                    assertThat(outcome.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
                    assertThat(coordinator.resources().worker()).isEqualTo(AgentExecutionCoordinator.WorkerState.BODY_RETURNED);
                    assertThat(protocol.partialAnswer()).isEmpty();
                    assertThat(outcome.collector().partialAnswer()).isEmpty();
                    var queue = session.delivery.next(0);
                    assertThat(queue.event()).isNull();
                    assertThat(queue.terminal()).isNull();

                    var expected = switch (scenario) {
                        case "sales", "multi", "no-tool" -> NORMAL_FINISH;
                        case "done-cancel", "cancel-proof" -> TRUSTED_CANCEL_CONVERGENCE;
                        case "deadline-eof", "ready-expired" -> TIMEOUT_CONVERGENCE;
                        default -> STREAM_FAILURE_CONVERGENCE;
                    };
                    assertThat(coordinator.observe()).isEqualTo(expected);
                    verifyNoInteractions(finishes);
                    if (expected == NORMAL_FINISH) {
                        assertThat(protocol.complete() && protocol.naturalEof() && protocol.decoderEnded() && protocol.collectorEnded()).isTrue();
                        assertCandidate(coordinator, scenario);
                        var scope = new AgentFinishService.ExecutionScope(row.getConversationId(), execution, row.getRequestId());
                        assertThatThrownBy(() -> finishes.finishCollected(identity, scope, protocol.collector()))
                                .isInstanceOfSatisfying(BusinessException.class, failure ->
                                        assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.UPSTREAM_PROTOCOL_ERROR));
                    } else {
                        assertThat(coordinator.verifiedCandidate()).isEmpty();
                        assertThat(protocol.candidate()).isEmpty();
                        assertThat(protocol.complete()).isFalse();
                        if (scenario.equals("unsafe")) {
                            assertThat(protocol.collector().doneReceived()).isTrue();
                            assertThat(protocol.fault()).isEqualTo(AgentSseReceiver.Fault.PROTOCOL_FAILURE);
                        }
                        if (scenario.equals("interrupt")) assertThat(protocol.fault().name()).isEqualTo("MISSING_DONE");
                        if (scenario.equals("deadline-eof") || scenario.equals("done-cancel")) {
                            assertThat(protocol.naturalEof() && protocol.decoderEnded() && protocol.collectorEnded()).isTrue();
                        }
                    }
                    decision = coordinator.snapshot();
                    assertThat(decision.persistenceOutcome()).isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.NOT_STARTED);
                    if (finishCase != FinishCase.NONE) checkFinish(run, session, protocol, proof, finishCase, messageSeq);
                } finally {
                    proof.release.countDown();
                }
            }
            assertPeer(python.finish(), run, scenario, toolCount);
        } finally {
            evidenceProbe.observation = null;
        }
        int expectedReads = Set.of("interrupt", "seq", "binding", "done-cancel", "deadline-eof").contains(scenario) ? 0 : 1;
        if (!Set.of(FinishCase.NONE, FinishCase.CANCELLED, FinishCase.SCOPE, FinishCase.EXPIRED).contains(finishCase)) expectedReads++;
        assertThat(proof.queries.get()).isEqualTo(expectedReads);
        assertThat(proof.sqlError.get()).isEqualTo(scenario.equals("db-timeout") || finishCase == FinishCase.TIMEOUT ? 3024 : 0);
        verify(analytics, times(toolCount)).salesSummary(merchant, RANGE);
        if (finishCase == FinishCase.NONE) assertReceipts(execution, scenario, toolCount);
        boolean succeeded = Set.of(FinishCase.COMMIT, FinishCase.RACE, FinishCase.DETACHED).contains(finishCase);
        String status = succeeded ? "SUCCEEDED"
                : Set.of(FinishCase.CANCELLED, FinishCase.EXPIRED).contains(finishCase) ? "INTERRUPTED" : "RUNNING";
        String storedStatus = executionMapper.findOwned(merchant, user, conversation, execution).getStatus();
        assertThat(storedStatus).isEqualTo(status);
        assertThat(conversations.findOwnedById(merchant, user, conversation).getNextMessageSeq())
                .isEqualTo(messageSeq + (succeeded ? 1 : 0));
        boolean assistantPresent = messageMapper.findRole(merchant, conversation, execution, "ASSISTANT") != null;
        assertThat(assistantPresent).isEqualTo(succeeded);
        System.out.printf("B3 %s/%s: execution=%s P01=1 P02=%d Analytics=%d DB evidence reads=%d DB error=%d D3=%s "
                        + "pre_finish_delta=0 partial=0 DB status=%s assistant=%s Python exit=0 Java HTTP=CONFIRMED tasks=0%n",
                scenario, finishCase, execution, toolCount, toolCount, proof.queries.get(), proof.sqlError.get(),
                decision.selectedPath(), storedStatus, assistantPresent);
    }

    private void checkFinish(StartResult run, B33IsolatedCoordinator session,
            AgentSseReceiver.ProtocolOutcome protocol, EvidenceObservation proof,
            FinishCase finishCase, long messageSeq) throws Exception {
        var row = run.execution();
        var scope = new AgentFinishService.ExecutionScope(row.getConversationId(), row.getId(), row.getRequestId());
        if (finishCase == FinishCase.EXPIRED) {
            var expiredClock = Clock.fixed(row.getDeadlineAt(), ZoneId.of("UTC"));
            var expired = new com.shoppilot.backend.service.AgentExecutionService(conversations, executionMapper, messageMapper,
                    authentication, grants, expiredClock, json, manager);
            var result = B33IsolatedCoordinator.finishReal(new AgentFinishService(expired), identity,
                    scope, row.getDeadlineAt(), protocol, verifier);
            assertThat(result.committedAnswer()).isNull();
            assertThat(result.execution().getErrorCode()).isEqualTo(ErrorCode.AGENT_TIMEOUT.name());
            assertThat(session.delivery.terminal()).isNull();
            return;
        }
        if (finishCase == FinishCase.SCOPE) {
            for (var outsider : List.of(createActor(true).identity, createActor(false).identity)) {
                assertThatThrownBy(() -> B33IsolatedCoordinator.finishReal(finishes, outsider, scope, row.getDeadlineAt(), protocol, verifier))
                        .isInstanceOfSatisfying(BusinessException.class,
                                failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
            }
            var otherConversation = new AgentFinishService.ExecutionScope(createConversation(), scope.executionId(), scope.requestId());
            assertThatThrownBy(() -> B33IsolatedCoordinator.finishReal(finishes, identity, otherConversation, row.getDeadlineAt(), protocol, verifier))
                    .isInstanceOfSatisfying(BusinessException.class,
                            failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.UPSTREAM_PROTOCOL_ERROR));
            assertThat(session.delivery.terminal()).isNull();
            return;
        }
        var answer = session.coordinator.verifiedCandidate().map(AgentResultEvidenceVerifier.VerifiedCandidate::answer).orElse(null);
        if (finishCase == FinishCase.DETACHED) session.delivery.httpEnded();
        if (Set.of(FinishCase.MISSING, FinishCase.ARGUMENTS, FinishCase.CALL_ID, FinishCase.SEQUENCE, FinishCase.PENDING,
                FinishCase.UNKNOWN, FinishCase.FAILED).contains(finishCase)) {
            changeBeforeFinish(row.getId(), finishCase);
        }
        if (finishCase == FinishCase.RACE) {
            var pool = resources.pool(2);
            var first = pool.submit(session::publishFinish);
            try {
                assertThat(proof.resultReady.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(session.delivery.terminal()).isNull();
                assertThat(messageMapper.findRole(merchant, conversation, row.getId(), "ASSISTANT")).isNull();
                var entered = new CountDownLatch(1);
                var repeat = pool.submit(() -> {
                    entered.countDown();
                    return B33IsolatedCoordinator.finishReal(finishes, identity, scope, row.getDeadlineAt(), protocol, verifier);
                });
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(session.coordinator.persistSelected()).isEmpty();
                proof.release.countDown();
                assertThat(repeat.get(8, TimeUnit.SECONDS).committedAnswer()).isNull();
                first.get(8, TimeUnit.SECONDS);
            } finally {
                proof.release.countDown();
            }
        } else {
            session.publishFinish();
        }

        var delivered = session.delivery.terminal();
        if (Set.of(FinishCase.COMMIT, FinishCase.RACE, FinishCase.DETACHED).contains(finishCase)) {
            var stored = executionMapper.findOwned(merchant, user, conversation, row.getId());
            var assistant = messageMapper.findRole(merchant, conversation, row.getId(), "ASSISTANT");
            assertThat(assistant.content()).isEqualTo(answer).doesNotContain("999.99");
            assertThat(assistant.seqNo()).isEqualTo(messageSeq);
            var wire = (AgentEvent.RealExecutionResult) protocol.result().orElseThrow().done().executionResult();
            assertThat(stored.getModelName()).isEqualTo(wire.modelName());
            assertThat(json.readTree(stored.getModelUsage()).size()).isEqualTo(wire.modelUsage().size());
            assertThat(json.readTree(stored.getToolCalls()).size()).isEqualTo(wire.toolCalls().size());
            if (finishCase == FinishCase.DETACHED) assertThat(delivered).isNull();
            else {
                assertThat(delivered.outcome()).isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.COMMITTED);
                assertThat(delivered.committedAnswer()).isEqualTo(assistant.content());
            }
            var replay = B33IsolatedCoordinator.finishReal(finishes, identity, scope, row.getDeadlineAt(), protocol, verifier);
            assertThat(replay.execution().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(replay.committedAnswer()).isNull();
            assertThat(messageMapper.findRole(merchant, conversation, row.getId(), "ASSISTANT").id()).isEqualTo(assistant.id());
        } else {
            assertThat(delivered.committedAnswer()).isNull();
            assertThat(delivered.status()).isEqualTo(finishCase == FinishCase.CANCELLED ? "INTERRUPTED" : "FAILED");
            assertThat(delivered.outcome()).isEqualTo(finishCase == FinishCase.CANCELLED
                    ? AgentExecutionCoordinator.PersistenceOutcome.COMMITTED : AgentExecutionCoordinator.PersistenceOutcome.NO_FINAL_EVIDENCE);
        }
    }

    private void changeBeforeFinish(long execution, FinishCase changed) {
        String sql = switch (changed) {
            case MISSING -> "DELETE FROM agent_tool_receipt";
            case ARGUMENTS -> "UPDATE agent_tool_receipt SET tool_arguments=JSON_SET(tool_arguments, '$.end_time', '2026-11-04T16:00:00.000Z')";
            case CALL_ID -> "UPDATE agent_tool_receipt SET tool_call_id='b34-wrong-id'";
            case SEQUENCE -> "UPDATE agent_tool_receipt SET tool_seq=2";
            case PENDING -> "UPDATE agent_tool_receipt SET tool_status='PENDING', tool_result=NULL, completed_at=NULL, duration_ms=NULL";
            case UNKNOWN, FAILED -> "UPDATE agent_tool_receipt SET tool_status='" + changed.name() + "', tool_result=NULL, error_code='TOOL_TIMEOUT'";
            default -> throw new AssertionError("Missing receipt mutation");
        };
        assertThat(jdbc.update(sql + " WHERE execution_id=? AND tool_seq=1 AND tool_status='SUCCEEDED'", execution)).isEqualTo(1);
    }

    private void assertCandidate(AgentExecutionCoordinator coordinator, String scenario) {
        var candidate = coordinator.verifiedCandidate().orElseThrow();
        var protocol = coordinator.protocolOutcome().orElseThrow();
        var terminal = (AgentEvent.RealExecutionResult) protocol.result().orElseThrow().done().executionResult();
        assertThat(candidate.providerReports()).isEqualTo(terminal.modelUsage());
        if (scenario.equals("no-tool")) {
            assertThat(candidate.answer()).isEqualTo(AgentResultEvidenceVerifier.SAFE_GREETING);
            assertThat(candidate.facts()).isEmpty();
            assertThat(terminal.promptTokens()).isEqualTo("0");
            assertThat(terminal.completionTokens()).isEqualTo("2");
            assertThat(terminal.modelName()).isEqualTo("b33-actual-1");
            return;
        }
        boolean multi = scenario.equals("multi");
        assertThat(terminal.modelName()).isEqualTo(multi ? "b33-actual-3" : "b33-actual-2");
        assertThat(terminal.promptTokens()).isEqualTo(multi ? "18" : "7");
        assertThat(terminal.completionTokens()).isEqualTo(multi ? "10" : "5");
        assertThat(candidate.providerReports()).extracting(AgentEvent.ModelUsage::callSeq)
                .containsExactlyElementsOf(multi ? List.of(1, 2, 3) : List.of(1, 2));
        assertThat(candidate.providerReports()).extracting(AgentEvent.ModelUsage::model)
                .containsExactlyElementsOf(multi ? List.of("b33-actual-1", "b33-actual-2", "b33-actual-3")
                        : List.of("b33-actual-1", "b33-actual-2"));
        assertThat(candidate.facts()).extracting(fact -> fact.reference().toolSeq())
                .containsExactlyElementsOf(multi ? List.of(1, 2) : List.of(1));
        assertThat(candidate.facts()).extracting(fact -> fact.reference().modelCallId())
                .containsExactlyElementsOf(candidate.providerReports().subList(0, multi ? 2 : 1).stream()
                        .map(AgentEvent.ModelUsage::modelCallId).toList());
        assertThat(candidate.answer()).contains(multi ? "32.75 CNY，支付订单 2 笔" : "12.50 CNY，支付订单 1 笔",
                        START, END, "Asia/Shanghai", "PAID_AT_GROSS")
                .doesNotContain("999.99", "45.25");
    }

    private void assertPeer(JsonNode report, StartResult run, String scenario, int tools) {
        var row = run.execution();
        assertThat(report.path("mode").asString()).isEqualTo(scenario);
        assertThat(report.path("request_id").asString()).isEqualTo(row.getRequestId());
        assertThat(report.path("execution_id").asString()).isEqualTo(row.getId().toString());
        assertThat(report.path("conversation_id").asString()).isEqualTo(row.getConversationId().toString());
        assertThat(report.path("grant_digest").asString()).isEqualTo(ExecutionGrantService.digest(run.grant().raw()));
        var http = report.path("java_http");
        assertThat(http.size()).isEqualTo(tools + 1);
        for (int i = 0; i < http.size(); i++) {
            assertThat(http.get(i).path("path").asString()).isEqualTo(i == 0 ? P01 : P02);
            assertThat(http.get(i).path("status").asInt()).isEqualTo(200);
        }
        var toolFacts = report.path("tool_facts");
        assertThat(toolFacts.size()).isEqualTo(tools);
        for (int i = 0; i < tools; i++) {
            boolean secondMulti = scenario.equals("multi") && i == 1;
            assertThat(toolFacts.get(i).path("amount").asString()).isEqualTo(secondMulti ? "32.75" : "12.50");
            assertThat(toolFacts.get(i).path("orders").asString()).isEqualTo(secondMulti ? "2" : "1");
        }
        assertThat(report.path("model_calls").asInt()).isEqualTo(scenario.equals("multi") ? 3 : tools == 0 ? 1 : 2);
        for (String field : List.of("reservation", "running", "j01")) assertThat(report.path(field).asInt()).isEqualTo(1);
        assertThat(report.path("j01_status").asInt()).isEqualTo(200);
        assertThat(report.path("injected").asInt()).isEqualTo(tools > 0 || scenario.equals("unsafe") ? 1 : 0);
        assertThat(report.path("wire_done").asInt()).isEqualTo(scenario.equals("interrupt") ? 0 : 1);
        assertThat(report.path("done_ack").asInt()).isEqualTo(scenario.equals("interrupt") ? 0 : 1);
        var abandoned = report.path("abandoned_execution_ids");
        assertThat(abandoned.isArray()).isTrue();
        if (scenario.equals("interrupt")) {
            assertThat(report.path("abandoned").asInt(-1)).isEqualTo(1);
            assertThat(abandoned.size()).isEqualTo(1);
            assertThat(abandoned.get(0).asString()).isEqualTo(row.getId().toString());
        } else {
            assertThat(report.path("abandoned").asInt(-1)).isZero();
            assertThat(abandoned.size()).isZero();
        }
        var closed = report.path("closed");
        assertThat(closed.path("CONNECTION").asInt()).isEqualTo(1);
        assertThat(closed.path("MODEL_CONNECTION").asInt()).isEqualTo(1);
        assertThat(closed.path("TOOL_CONNECTION").asInt(0)).isEqualTo(tools);
        assertThat(closed.path("P01_REQUEST").asInt()).isEqualTo(1);
        assertThat(report.path("model_cleanup").get(0).asString()).isEqualTo("closed");
    }

    private List<Map<String, Object>> receipts(long execution) {
        return jdbc.queryForList("""
                SELECT CONVERT(tool_call_id USING utf8mb4) AS call_id, tool_seq, tool_name, tool_arguments, tool_status, tool_result
                  FROM agent_tool_receipt WHERE execution_id=? ORDER BY tool_seq
                """, execution);
    }

    private void assertReceipts(long execution, String scenario, int count) {
        var rows = receipts(execution);
        assertThat(rows).hasSize(count);
        for (int n = 0; n < count; n++) {
            var receipt = rows.get(n);
            assertThat(receipt.get("call_id")).isEqualTo("b33-sales-" + (n + 1));
            assertThat(receipt.get("tool_seq")).isEqualTo(n + 1);
            assertThat(receipt.get("tool_name")).isEqualTo("get_sales_summary");
            assertThat(json.readTree((String) receipt.get("tool_arguments"))).isEqualTo(json.valueToTree(
                    Map.of("start_time", START, "end_time", END, "time_zone", "Asia/Shanghai")));
            if (Set.of("pending", "unknown").contains(scenario)) {
                assertThat(receipt.get("tool_status")).isEqualTo(scenario.equals("pending") ? "PENDING" : "UNKNOWN");
                assertThat(receipt.get("tool_result")).isNull();
            } else {
                assertThat(receipt.get("tool_status")).isEqualTo("SUCCEEDED");
                var result = json.readTree((String) receipt.get("tool_result"));
                boolean secondMulti = scenario.equals("multi") && n == 1;
                assertThat(result.path("sales_amount").asString()).isEqualTo(secondMulti ? "32.75" : "12.50");
                assertThat(result.path("paid_order_count").asString()).isEqualTo(secondMulti ? "2" : "1");
                assertThat(result.path("basis").asString()).isEqualTo("PAID_AT_GROSS");
                assertThat(result.path("currency").asString()).isEqualTo("CNY");
            }
        }
    }

    private void changeOwnedReceiptForTest(long execution, String scenario) {
        boolean unknown = scenario.equals("unknown");
        assertThat(jdbc.update("""
                UPDATE agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id SET
                    r.tool_status=?, r.tool_result=NULL, r.error_code=?, r.completed_at=?, r.duration_ms=?
                WHERE r.execution_id=? AND r.tool_seq=1 AND r.tool_status='SUCCEEDED'
                    AND e.merchant_id=? AND e.user_id=? AND e.conversation_id=?
                """, unknown ? "UNKNOWN" : "PENDING", unknown ? "TOOL_TIMEOUT" : null,
                unknown ? utc(clock.instant()) : null, unknown ? 0 : null, execution, merchant, user, conversation)).isEqualTo(1);
    }

    private void order(long owner, String time, String amount) {
        var paid = utc(Instant.parse(time));
        var money = new BigDecimal(amount);
        long id = insert("""
                INSERT INTO orders (merchant_id, order_no, status, order_amount, paid_amount, ordered_at, paid_at)
                VALUES (?, ?, 'PAID', ?, ?, ?, ?)
                """, owner, "b33-" + UUID.randomUUID(), money, money, paid.minusMinutes(1), paid);
        orders.put(id, owner);
    }

    private final class PythonPeer implements AutoCloseable {
        final Process process;
        final BufferedReader output;
        final String secret = UUID.randomUUID().toString();
        final URI origin;
        JsonNode report;

        PythonPeer(String scenario) throws Exception {
            Path root = Path.of("../agent-python").toRealPath();
            var builder = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(), "-B",
                    "tests/b33_isolated_peer.py", scenario).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            var env = builder.environment();
            env.clear();
            for (String name : List.of("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP")) {
                var value = System.getenv(name);
                if (value != null) env.put(name, value);
            }
            env.put("PYTHONPATH", root.toString());
            env.put("JAVA_INTERNAL_BASE_URL", "http://127.0.0.1:" + javaPort);
            env.put("PYTHON_TO_JAVA_SERVICE_KEY", incoming);
            env.put("JAVA_TO_PYTHON_SERVICE_KEY", outgoing);
            env.put("SHOPPILOT_B33_TEST_CONTROL", secret);
            process = builder.start();
            childShutdownConfirmed = false;
            output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            try {
                var ready = line(10);
                origin = URI.create(ready.get("ready").asString());
                assertThat(origin.getScheme()).isEqualTo("http");
                assertThat(origin.getHost()).isEqualTo("127.0.0.1");
                assertThat(origin.getPort()).isPositive();
            } catch (Exception | AssertionError failure) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                throw failure;
            }
        }

        private JsonNode line(int waitSeconds) throws Exception {
            var line = resources.pool(1).submit(output::readLine).get(waitSeconds, TimeUnit.SECONDS);
            assertThat(line != null && line.length() <= 8192).as("bounded Python evidence line").isTrue();
            assertThat(List.of(incoming, outgoing, secret, session.token()).stream().noneMatch(line::contains))
                    .as("credential not in Python evidence").isTrue();
            return json.readTree(line);
        }

        void control(String path) throws Exception {
            var request = HttpRequest.newBuilder(origin.resolve("/__b33/" + path))
                    .header("X-B33-Control", secret).timeout(Duration.ofSeconds(22))
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            assertThat(agentHttpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode())
                    .as("test barrier %s", path).isEqualTo(200);
        }

        JsonNode finish() throws Exception {
            if (report != null) return report;
            assertThat(!javaIoStarted || javaIo != null && javaIo.ioClosed())
                    .as("先确认 Java I/O 及实际承载线程已退出").isTrue();
            control("stop/peer");
            var evidence = line(15);
            assertThat(process.waitFor(8, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as("Python process outcome %s", evidence.path("error").asString()).isZero();
            for (String field : List.of("pending_tasks", "active_slots", "unconfirmed_resources")) {
                assertThat(evidence.path("registry").path(field).asInt(-1)).isZero();
            }
            assertThat(evidence.path("java_client_closed").asBoolean()).isTrue();
            System.out.println("B3-3 Python peer CLOSED: exit=0, Registry active=0, Java I/O inactive");
            childShutdownConfirmed = true;
            report = evidence;
            return report;
        }

        @Override public void close() throws Exception {
            try {
                if (report == null && process.isAlive()) {
                    for (String gate : List.of("multi", "done", "eof")) control("release/" + gate);
                    finish();
                }
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    boolean exited = process.waitFor(5, TimeUnit.SECONDS);
                    System.err.println("B3-3 Python peer graceful closure unconfirmed; forced disposal "
                            + (exited ? "exit=" + process.exitValue() : "still alive"));
                }
                output.close();
            }
        }
    }

    private static final class TestClock extends Clock {
        final Clock base;
        final AtomicReference<Instant> now = new AtomicReference<>();
        TestClock(Clock base) { this.base = base; }
        @Override public ZoneId getZone() { return base.getZone(); }
        @Override public Clock withZone(ZoneId zone) { return base.withZone(zone); }
        @Override public Instant instant() { var value = now.get(); return value == null ? base.instant() : value; }
    }

    private record EvidenceObservation(String scenario, long execution, FinishCase finishCase, CountDownLatch resultReady, CountDownLatch release,
                                       AtomicInteger queries, AtomicInteger sqlError) {
        EvidenceObservation(String scenario, long execution, FinishCase finishCase) {
            this(scenario, execution, finishCase, new CountDownLatch(1), new CountDownLatch(1), new AtomicInteger(), new AtomicInteger());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class EvidenceFaultConfig {
        @Bean EvidenceProbe evidenceProbe() { return new EvidenceProbe(); }
    }

    @Intercepts({
            @Signature(type = Executor.class, method = "query",
                    args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
            @Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class})
    })
    static class EvidenceProbe implements Interceptor {
        volatile EvidenceObservation observation;

        @Override public Object intercept(Invocation call) throws Throwable {
            var current = observation;
            if (current == null) return call.proceed();
            if (call.getTarget() instanceof StatementHandler handler) {
                var sql = handler.getBoundSql();
                boolean timed = current.scenario.equals("db-timeout")
                        || current.finishCase == FinishCase.TIMEOUT && current.queries.get() == 2;
                if (timed && targetsTimeout(sql, current.execution)) {
                    // 只修改本次测试的真实 MySQL 核验语句；服务器超时后走原有异常路径。
                    String delayed = sql.getSql().replaceFirst("MAX_EXECUTION_TIME\\([0-9]+\\)", "MAX_EXECUTION_TIME(50)")
                            .replace("ORDER BY r.tool_seq", "AND SLEEP(1) = 0\nORDER BY r.tool_seq");
                    SystemMetaObject.forObject(sql).setValue("sql", delayed);
                }
                return call.proceed();
            }
            var mapper = (MappedStatement) call.getArgs()[0];
            if (!mapper.getId().endsWith("AgentToolReceiptMapper.readEvidence")
                    || !owned(call.getArgs()[1], current.execution)) return call.proceed();
            int reads = current.queries.incrementAndGet();
            try {
                Object result = call.proceed();
                if (Set.of("cancel-proof", "ready-expired").contains(current.scenario)
                        || current.finishCase == FinishCase.RACE && reads == 2) {
                    current.resultReady.countDown();
                    assertThat(current.release.await(8, TimeUnit.SECONDS)).isTrue();
                }
                return result;
            } catch (Throwable failure) {
                for (var cause = failure; cause != null; cause = cause.getCause()) {
                    if (cause instanceof SQLException sql) {
                        current.sqlError.set(sql.getErrorCode());
                        break;
                    }
                }
                throw failure;
            }
        }

        static boolean targetsTimeout(BoundSql sql, long execution) {
            return sql.getSql().contains("AS sales_fact") && owned(sql.getParameterObject(), execution);
        }

        private static boolean owned(Object parameters, long execution) {
            return parameters instanceof Map<?, ?> map && map.containsKey("executionId")
                    && Long.valueOf(execution).equals(map.get("executionId"));
        }
    }
}
