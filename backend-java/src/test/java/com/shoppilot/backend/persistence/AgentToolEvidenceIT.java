package com.shoppilot.backend.persistence;

import com.shoppilot.backend.agent.client.AgentSseReceiver;
import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.client.AgentStreamErrorReader;
import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.B33WireFixture;
import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.agent.sse.SseDecoder;
import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.service.AgentExecutionService.StartResult;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentResultEvidenceVerifier;
import com.shoppilot.backend.service.AgentStreamRequestFactory;
import com.shoppilot.backend.service.AnalyticsService;
import com.shoppilot.backend.service.SalesSummaryToolService;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class)
class AgentToolEvidenceIT extends ExecutionFixture {
    private static final String START = "2026-11-01T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final StatisticsQuery RANGE = new StatisticsQuery(Instant.parse(START), Instant.parse(END));
    private static final String SPOOFED = "模型伪造销售额 999.99 CNY";
    @Autowired AgentResultEvidenceVerifier evidence;
    @Autowired AgentFinishService finish;
    @Autowired AgentStreamRequestFactory requestFactory;
    @Autowired SalesSummaryToolService sales;
    @Autowired HttpClient agentHttpClient;
    @Autowired InternalServiceAuthenticator authentication;
    @MockitoSpyBean AnalyticsService analytics;

    @DynamicPropertySource
    static void isolateApplication(DynamicPropertyRegistry registry) {
        AuthIntegrationTarget.isolateSpringApplication(registry);
    }

    @Override @BeforeEach
    void fixtures() {
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).isEqualTo("8.0.46");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.TABLES
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_tool_receipt'
                """, Integer.class)).isEqualTo(1);
        super.fixtures();
    }

    @Override @AfterEach
    void cleanup() {
        if (baseline == null || !resources.canClean("B3-3 tool receipts")) return;
        if (resources.attempt("复核回执清理目标", () -> verifyDatabaseTarget(dataSource, jdbc))) {
            ownedExecutions.forEach((execution, owner) -> resources.attempt("清理本轮 B3-3 回执", () -> jdbc.update("""
                    DELETE r FROM agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id
                    WHERE e.id=? AND e.conversation_id=? AND e.merchant_id=? AND e.user_id=?
                    """, execution, owner, merchant, user)));
        }
        super.cleanup();
    }

    @Override Map<String, Long> counts() {
        var counts = super.counts();
        counts.put("agent_tool_receipt", jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt", Long.class));
        return counts;
    }

    @Test
    void loopbackSseUsesOnlyTheLastJavaReceiptAndCannotEnterMockFinish() throws Exception {
        var run = start("b33-http", "销售统计");
        var scope = scope(run);
        saveTwo(run);
        var done = terminal(run).put("seq", 3);
        addSecondReference(done);
        String wire = B33WireFixture.wire("status", B33WireFixture.status(done))
                + B33WireFixture.wire("delta", B33WireFixture.header(done, 2).put("text", SPOOFED))
                + B33WireFixture.wire("done", done);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/agent/stream", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.getResponseHeaders().set("X-Request-ID", scope.requestId());
                exchange.getResponseHeaders().set("X-ShopPilot-Internal-SSE", "b3-3");
                byte[] bytes = wire.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        var before = counts();
        server.start();
        try {
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var client = new AgentStreamClient(agentHttpClient, origin, authentication, clock, new AgentStreamErrorReader(json));
            var opened = client.newCall(requestFactory.create(identity, scope), run.grant(), true).open();
            assertThat(opened).isInstanceOf(AgentStreamClient.StreamResponse.class);
            var receiver = new AgentSseReceiver((AgentStreamClient.StreamResponse) opened, context(done),
                    (input, stopped) -> evidence.verify(identity, scope, run.execution().getDeadlineAt(), input, stopped));
            var outcome = receiver.receive(event -> { throw new AssertionError("real mode must not publish events"); });
            var protocol = receiver.protocolOutcome().orElseThrow();
            assertThat(protocol.complete()).isTrue();
            assertThat(protocol.partialAnswer()).isEmpty();
            var candidate = protocol.candidate().orElseThrow();
            assertThat(candidate.answer()).contains("91.00 CNY", "3 笔", START, END, "PAID_AT_GROSS")
                    .doesNotContain("12.50", "103.50", "999.99");
            assertThat(candidate.facts()).extracting(AgentResultEvidenceVerifier.SalesFact::amount)
                    .containsExactly("12.50", "91.00");
            assertThat(candidate.providerReports()).extracting(AgentEvent.ModelUsage::model)
                    .containsExactly("qwen-serving-version", "qwen-serving-version");
            assertThatThrownBy(() -> finish.finishCollected(identity, scope, outcome.collector()))
                    .hasMessage(com.shoppilot.backend.common.exception.ErrorCode.UPSTREAM_PROTOCOL_ERROR.getMessage());
            assertThat(outcome.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
        } finally {
            server.stop(0);
        }
        verify(analytics, times(2)).salesSummary(merchant, RANGE);
        assertThat(counts()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_execution WHERE id=?", String.class, scope.executionId()))
                .isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT'",
                Integer.class, scope.executionId())).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "omitted", "drift", "PENDING", "UNKNOWN", "FAILED", "merchant", "user", "execution", "deadline"})
    void rejectsEvidenceWithoutChangingReceiptsOrReplayingAnalytics(String scenario) {
        var run = start("b33-case", "销售统计");
        var done = terminal(run);
        switch (scenario) {
            case "missing", "deadline" -> { }
            case "omitted" -> saveTwo(run);
            case "drift" -> {
                saveOne(run);
                ((ObjectNode) done.path("execution_result").path("tool_calls").get(0).get("arguments"))
                        .put("end_time", "2026-11-04T16:00:00.000Z");
            }
            case "PENDING", "UNKNOWN", "FAILED" -> insertStatus(run, scenario);
            default -> saveOne(run);
        }
        var scope = scope(run);
        var finalDeadline = run.execution().getDeadlineAt();
        var reader = switch (scenario) {
            case "merchant" -> createActor(true).identity;
            case "user" -> createActor(false).identity;
            default -> identity;
        };
        if (scenario.equals("execution")) {
            var other = startIn(createConversation(), "b33-other", "销售统计");
            scope = scope(other);
            finalDeadline = other.execution().getDeadlineAt();
            done.put("execution_id", scope.executionId().toString()).put("conversation_id", scope.conversationId().toString())
                    .put("requestId", scope.requestId());
        }
        var expectedScope = scope;
        var input = parse(done, "");
        var initial = counts();
        var deadline = scenario.equals("deadline") ? clock.instant() : finalDeadline;
        assertThatThrownBy(() -> evidence.verify(reader, expectedScope, deadline, input, () -> false))
                .isInstanceOf(AgentResultEvidenceVerifier.EvidenceRejected.class).hasNoCause();
        assertThat(counts()).isEqualTo(initial);
        int calls = switch (scenario) {
            case "omitted" -> 2;
            case "drift", "merchant", "user", "execution" -> 1;
            default -> 0;
        };
        verify(analytics, times(calls)).salesSummary(merchant, RANGE);
    }

    @Test
    void noToolSuccessRequiresEmptyDatabaseAndFixedAnswer() {
        var run = start("b33-greeting", "你好");
        var scope = scope(run);
        var done = terminal(run).put("seq", 3);
        var result = (ObjectNode) done.get("execution_result");
        var models = (ArrayNode) result.get("model_usage");
        models.remove(0);
        ((ObjectNode) models.get(0)).put("call_seq", 1);
        ((ArrayNode) result.get("tool_calls")).removeAll();
        var greeting = parse(done, AgentResultEvidenceVerifier.SAFE_GREETING);
        assertThat(evidence.verify(identity, scope, run.execution().getDeadlineAt(), greeting, () -> false).orElseThrow().answer())
                .isEqualTo(AgentResultEvidenceVerifier.SAFE_GREETING);
        assertThatThrownBy(() -> evidence.verify(identity, scope, run.execution().getDeadlineAt(), parse(done, SPOOFED), () -> false))
                .isInstanceOf(AgentResultEvidenceVerifier.EvidenceRejected.class);
        saveOne(run);
        assertThatThrownBy(() -> evidence.verify(identity, scope, run.execution().getDeadlineAt(), greeting, () -> false))
                .isInstanceOf(AgentResultEvidenceVerifier.EvidenceRejected.class);
    }

    private void saveOne(StartResult run) {
        doReturn(summary("12.50", "1")).when(analytics).salesSummary(merchant, RANGE);
        sales.execute(grants.verifySalesSummary(run.grant().raw(), run.execution().getRequestId()),
                run.grant().raw(), "sales-1", RANGE);
    }

    private void saveTwo(StartResult run) {
        saveOne(run);
        doReturn(summary("91.00", "3")).when(analytics).salesSummary(merchant, RANGE);
        sales.execute(grants.verifySalesSummary(run.grant().raw(), run.execution().getRequestId()),
                run.grant().raw(), "sales-2", RANGE);
    }

    private void insertStatus(StartResult run, String state) {
        var now = clock.instant();
        jdbc.update("""
                INSERT INTO agent_tool_receipt
                (execution_id, tool_call_id, tool_seq, tool_name, tool_arguments, tool_status,
                 error_code, created_at, completed_at, duration_ms)
                VALUES (?, ?, 1, 'get_sales_summary', ?, ?, ?, ?, ?, ?)
                """, run.execution().getId(), "sales-1".getBytes(StandardCharsets.UTF_8),
                terminal(run).path("execution_result").path("tool_calls").get(0).get("arguments").toString(), state,
                state.equals("PENDING") ? null : "TOOL_TIMEOUT", utc(now),
                state.equals("PENDING") ? null : utc(now), state.equals("PENDING") ? null : 0);
    }

    private static SalesSummaryView summary(String amount, String count) {
        return new SalesSummaryView(StatisticsIntervalView.from(RANGE), "CNY", "PAID_AT_GROSS", amount, count,
                true, List.of(new SalesSummaryView.Daily("fixture-daily-value", amount, count)));
    }

    private static AgentFinishService.ExecutionScope scope(StartResult run) {
        var row = run.execution();
        return new AgentFinishService.ExecutionScope(row.getConversationId(), row.getId(), row.getRequestId());
    }

    private static ObjectNode terminal(StartResult run) {
        var scope = scope(run);
        return B33WireFixture.done().put("requestId", scope.requestId()).put("execution_id", scope.executionId().toString())
                .put("conversation_id", scope.conversationId().toString());
    }

    private static void addSecondReference(ObjectNode done) {
        var result = (ObjectNode) done.get("execution_result");
        ((ObjectNode) result.path("model_usage").get(0)).put("proposed_tool_count", 2);
        var tools = (ArrayNode) result.get("tool_calls");
        tools.add(((ObjectNode) tools.get(0)).deepCopy().put("tool_seq", 2).put("tool_call_id", "sales-2"));
    }

    private static EventValidator.TrustedContext context(ObjectNode done) {
        return new EventValidator.TrustedContext(done.get("requestId").stringValue(),
                done.get("execution_id").stringValue(), done.get("conversation_id").stringValue());
    }

    private static ResultCollector.RealInput parse(ObjectNode done, String text) {
        var validator = new EventValidator(context(done), true);
        validator.validate(new SseDecoder.BusinessFrame("status", B33WireFixture.status(done).toString()));
        if (!text.isEmpty()) validator.validate(new SseDecoder.BusinessFrame("delta",
                B33WireFixture.header(done, 2).put("text", text).toString()));
        return new ResultCollector.RealInput((AgentEvent.Done) validator.validate(
                new SseDecoder.BusinessFrame("done", done.toString())), text);
    }
}
