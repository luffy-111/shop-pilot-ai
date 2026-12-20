package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper.Receipt;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SalesSummaryToolServiceTests {
    private static final Instant NOW = Instant.parse("2026-11-22T01:04:05.123Z");
    private static final Instant DEADLINE = NOW.plusSeconds(180);
    private static final String TRACE = "759aaba7-6ebe-4e13-bbb5-2b22f0f7d8fa";
    private static final String GRANT = "G".repeat(43);
    private static final StatisticsQuery INTERVAL = new StatisticsQuery(
            Instant.parse("2026-11-01T16:00:00Z"), Instant.parse("2026-11-02T16:00:00Z"));
    private static final SalesSummaryView SUMMARY = new SalesSummaryView(StatisticsIntervalView.from(INTERVAL),
            "CNY", "PAID_AT_GROSS", "0.00", "1", true, List.of(new SalesSummaryView.Daily("2026-11-02", "0.00", "1")));
    private final AuthorizedExecution scope = new AuthorizedExecution(
            new ExecutionIdentity(1L, 2L, new LoginSessionService.SessionIdentity("test:" + "a".repeat(64),
                    "test-session", 2L, 1L, "MERCHANT_ADMIN")), 4L, 3L, TRACE, DEADLINE);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ConversationMapper conversations = mock(ConversationMapper.class);
    private final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    private final AgentToolReceiptMapper receipts = mock(AgentToolReceiptMapper.class);
    private final ExecutionGrantService grants = mock(ExecutionGrantService.class);
    private final AnalyticsService analytics = mock(AnalyticsService.class);
    private final Clock clock = mock(Clock.class);
    private final AgentExecution execution = new AgentExecution();
    private SalesSummaryToolService service;
    private Receipt durable;
    private Receipt transactionRow;
    private boolean inTransaction;
    private int begins, commits;
    private int loseCommit;
    private boolean commitBeforeLosingReply;
    private boolean failVerification;

    @BeforeEach
    void setup() {
        var conversation = new Conversation();
        conversation.setId(3L);
        when(conversations.lockOwned(1L, 2L, 3L)).thenReturn(conversation);
        execution.setId(4L);
        execution.setMerchantId(1L);
        execution.setUserId(2L);
        execution.setConversationId(3L);
        execution.setExecutionSource("CHAT_API");
        execution.setStatus("RUNNING");
        execution.setRequestId(TRACE);
        execution.setDeadlineAt(DEADLINE);
        when(executions.lockOwned(1L, 2L, 3L, 4L)).thenAnswer(call -> {
            assertThat(inTransaction).isTrue();
            return execution;
        });
        when(clock.instant()).thenReturn(NOW);
        when(grants.verifySalesSummary(GRANT, TRACE)).thenAnswer(call -> {
            assertThat(inTransaction).isFalse();
            return scope;
        });
        when(analytics.salesSummary(1L, INTERVAL)).thenAnswer(call -> {
            assertThat(inTransaction).isFalse();
            assertThat(durable.status()).isEqualTo("PENDING");
            return SUMMARY;
        });
        when(transactions.getTransaction(any())).thenAnswer(call -> {
            assertThat(inTransaction).isFalse();
            var definition = call.<TransactionDefinition>getArgument(0);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            begins++;
            if (failVerification && begins == loseCommit + 1) throw new TransactionSystemException("test");
            inTransaction = true;
            transactionRow = durable;
            return new SimpleTransactionStatus();
        });
        doAnswer(call -> {
            inTransaction = false;
            commits++;
            if (commits != loseCommit || commitBeforeLosingReply) durable = transactionRow;
            if (commits == loseCommit) throw new TransactionSystemException("lost commit reply");
            return null;
        }).when(transactions).commit(any());
        doAnswer(call -> {
            inTransaction = false;
            return null;
        }).when(transactions).rollback(any());
        when(receipts.findCallId(eq(4L), any())).thenAnswer(call -> transactionRow == null ? null : transactionRow.id());
        when(receipts.lockCall(eq(4L), any())).thenAnswer(call -> transactionRow);
        when(receipts.insertPending(eq(4L), any(), anyInt(), anyString(), eq(NOW))).thenAnswer(call -> {
            transactionRow = new Receipt(9L, call.getArgument(2), "get_sales_summary", call.getArgument(3),
                    null, "PENDING", null, NOW, null, null);
            return 1;
        });
        when(receipts.complete(eq(4L), any(), eq(9L), anyString(), nullable(String.class), nullable(String.class),
                eq(NOW), anyLong())).thenAnswer(call -> {
            transactionRow = new Receipt(durable.id(), durable.sequence(), durable.name(), durable.arguments(),
                    call.getArgument(4), call.getArgument(3), call.getArgument(5), NOW, call.getArgument(6), call.getArgument(7));
            return 1;
        });
        var json = JsonMapper.builder().build();
        service = new SalesSummaryToolService(new InternalToolReceiptExecutor(conversations, executions, receipts,
                grants, clock, json, transactions, mock(DemoPolicy.class)), analytics, json);
    }

    @Test
    void locksAndCommitsOnBothSidesOfAnalyticsAndReplaysExactStoredResult() {
        assertThat(execute()).isEqualTo(SUMMARY);
        assertThat(durable.status()).isEqualTo("SUCCEEDED");
        assertThat(durable.durationMs()).isNotNegative();
        assertThat(durable.arguments()).contains("Asia/Shanghai").doesNotContain("merchant", "user", "boundary");
        var order = inOrder(transactions, conversations, executions, receipts, grants, analytics);
        order.verify(transactions).getTransaction(any());
        order.verify(conversations).lockOwned(1L, 2L, 3L);
        order.verify(executions).lockOwned(1L, 2L, 3L, 4L);
        order.verify(receipts).findCallId(eq(4L), any());
        order.verify(receipts).insertPending(eq(4L), any(), eq(1), anyString(), eq(NOW));
        order.verify(receipts).lockCall(eq(4L), any());
        order.verify(transactions).commit(any());
        order.verify(grants).verifySalesSummary(GRANT, TRACE);
        order.verify(analytics).salesSummary(1L, INTERVAL);
        order.verify(grants).verifySalesSummary(GRANT, TRACE);
        order.verify(transactions).getTransaction(any());
        order.verify(conversations).lockOwned(1L, 2L, 3L);
        order.verify(executions).lockOwned(1L, 2L, 3L, 4L);
        order.verify(receipts).complete(eq(4L), any(), eq(9L), eq("SUCCEEDED"), anyString(), isNull(), eq(NOW), anyLong());
        order.verify(transactions).commit(any());
        order.verify(grants).verifySalesSummary(GRANT, TRACE);
        assertThat(execute()).isEqualTo(SUMMARY);
        order.verify(transactions).getTransaction(any());
        order.verify(conversations).lockOwned(1L, 2L, 3L);
        order.verify(executions).lockOwned(1L, 2L, 3L, 4L);
        order.verify(receipts).findCallId(eq(4L), any());
        order.verify(receipts).lockCall(eq(4L), any());
        order.verify(transactions).commit(any());
        verify(receipts, times(1)).insertPending(eq(4L), any(), eq(1), anyString(), eq(NOW));
        verify(analytics, times(1)).salesSummary(1L, INTERVAL);
        var different = new StatisticsQuery(INTERVAL.startTime(), INTERVAL.endTime().plusSeconds(86400));
        expect(() -> service.execute(scope, GRANT, "sales-1", different), ErrorCode.PARAM_INVALID);
        assertThat(durable.status()).isEqualTo("SUCCEEDED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "UNKNOWN"})
    void uncertainOrInterruptedAttemptIsNeverRunAgain(String status) {
        durable = existing(status);
        expect(this::execute, ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verifyNoInteractions(analytics);
        verify(receipts, never()).insertPending(anyLong(), any(), anyInt(), anyString(), any());
    }

    @Test
    void definiteFailureIsStoredAndReplayedWithStableCode() {
        doThrow(new BusinessException(ErrorCode.INTERNAL_ERROR, "synthetic private detail", null))
                .when(analytics).salesSummary(1L, INTERVAL);
        expect(this::execute, ErrorCode.INTERNAL_ERROR);
        assertThat(durable.status()).isEqualTo("FAILED");
        assertThat(durable.result()).isNull();
        assertThat(durable.errorCode()).isEqualTo("INTERNAL_ERROR");
        expect(this::execute, ErrorCode.INTERNAL_ERROR);
        verify(analytics).salesSummary(1L, INTERVAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TOOL_TIMEOUT", "DATA_SERVICE_UNAVAILABLE"})
    void uncertainAnalyticsSavesUnknownWithoutAResult(String name) {
        var code = ErrorCode.valueOf(name);
        doThrow(new BusinessException(code)).when(analytics).salesSummary(1L, INTERVAL);
        expect(this::execute, code);
        assertThat(durable.status()).isEqualTo("UNKNOWN");
        assertThat(durable.result()).isNull();
        expect(this::execute, code);
        verify(analytics).salesSummary(1L, INTERVAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"terminal", "deadline", "request", "merchant", "user", "conversation", "source", "differentDeadline"})
    void lockedScopeMismatchCannotWriteReceiptOrRunQuery(String field) {
        switch (field) {
            case "terminal" -> execution.setStatus("SUCCEEDED");
            case "deadline" -> when(clock.instant()).thenReturn(DEADLINE);
            case "request" -> execution.setRequestId("not-the-bound-request");
            case "merchant" -> execution.setMerchantId(17L);
            case "user" -> execution.setUserId(18L);
            case "conversation" -> execution.setConversationId(19L);
            case "source" -> execution.setExecutionSource("chat_api");
            case "differentDeadline" -> execution.setDeadlineAt(DEADLINE.plusSeconds(1));
            default -> throw new AssertionError(field);
        }
        expect(this::execute, ErrorCode.EXECUTION_GRANT_INVALID);
        verifyNoInteractions(receipts, analytics);
        assertThat(durable).isNull();
    }

    @Test
    void revokedBetweenClaimAndQueryDoesNotLaunchAnalytics() {
        doThrow(new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID)).when(grants).verifySalesSummary(GRANT, TRACE);
        expect(this::execute, ErrorCode.EXECUTION_GRANT_INVALID);
        assertThat(durable.status()).isEqualTo("PENDING");
        verifyNoInteractions(analytics);
    }

    @Test
    void committedResultCannotBeReturnedAfterDeadlineOrOverwritten() {
        doAnswer(call -> {
            if (commits == 2) when(clock.instant()).thenReturn(DEADLINE);
            return scope;
        }).when(grants).verifySalesSummary(GRANT, TRACE);
        expect(this::execute, ErrorCode.EXECUTION_GRANT_INVALID);
        assertThat(durable.status()).isEqualTo("SUCCEEDED");
        assertThat(durable.result()).isNotNull();
        verify(analytics).salesSummary(1L, INTERVAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"revoked", "terminal", "deadline"})
    void authorizationOrExecutionChangesDuringQueryCannotCompleteReceipt(String reason) {
        doAnswer(call -> {
            switch (reason) {
                case "revoked" -> doThrow(new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID))
                        .when(grants).verifySalesSummary(GRANT, TRACE);
                case "terminal" -> execution.setStatus("INTERRUPTED");
                case "deadline" -> when(clock.instant()).thenReturn(DEADLINE);
                default -> throw new AssertionError(reason);
            }
            return SUMMARY;
        }).when(analytics).salesSummary(1L, INTERVAL);
        expect(this::execute, ErrorCode.EXECUTION_GRANT_INVALID);
        assertThat(durable.status()).isEqualTo("PENDING");
        assertThat(durable.result()).isNull();
        verify(analytics).salesSummary(1L, INTERVAL);
    }

    @Test
    void toolLimitAndConstraintFailureCannotDispatchAnalytics() {
        when(receipts.lastSequence(4L)).thenReturn(5, 4);
        expect(this::execute, ErrorCode.PARAM_INVALID);
        doThrow(new DuplicateKeyException("synthetic")).when(receipts).insertPending(eq(4L), any(), eq(5), anyString(), eq(NOW));
        expect(this::execute, ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verifyNoInteractions(analytics);
        assertThat(durable).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void admissionCommitLossRequiresTheExactCommittedClaim(boolean committed) {
        loseCommit = 1;
        commitBeforeLosingReply = committed;
        if (committed) assertThat(execute()).isEqualTo(SUMMARY);
        else expect(this::execute, ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(analytics, times(committed ? 1 : 0)).salesSummary(1L, INTERVAL);
        verify(receipts).insertPending(eq(4L), any(), eq(1), anyString(), eq(NOW));
        assertThat(begins).isEqualTo(committed ? 3 : 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"success-confirmed", "success-rolled-back", "failure-confirmed", "failure-rolled-back", "unreadable"})
    void finalCommitLossNeverReplaysAnalytics(String scenario) {
        loseCommit = 2;
        commitBeforeLosingReply = scenario.endsWith("-confirmed") || scenario.equals("unreadable");
        failVerification = scenario.equals("unreadable");
        if (scenario.startsWith("failure")) {
            doThrow(new BusinessException(ErrorCode.INTERNAL_ERROR)).when(analytics).salesSummary(1L, INTERVAL);
        }
        switch (scenario) {
            case "success-confirmed" -> assertThat(execute()).isEqualTo(SUMMARY);
            case "failure-confirmed" -> expect(this::execute, ErrorCode.INTERNAL_ERROR);
            default -> expect(this::execute, ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
        assertThat(begins).isEqualTo(3);
        if (scenario.endsWith("-rolled-back")) {
            assertThat(durable.status()).isEqualTo("PENDING");
            expect(this::execute, ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
        verify(analytics).salesSummary(1L, INTERVAL);
        verify(receipts).complete(eq(4L), any(), eq(9L), anyString(), nullable(String.class),
                nullable(String.class), eq(NOW), anyLong());
    }

    private SalesSummaryView execute() {
        return service.execute(scope, GRANT, "sales-1", INTERVAL);
    }

    private static void expect(Supplier<SalesSummaryView> operation, ErrorCode code) {
        assertThatThrownBy(operation::get).isInstanceOfSatisfying(BusinessException.class, error -> {
            assertThat(error.getErrorCode()).isEqualTo(code);
            assertThat(error.getMessage()).isEqualTo(code.getMessage());
        });
    }

    private static Receipt existing(String status) {
        boolean pending = Objects.equals("PENDING", status);
        return new Receipt(9L, 1, "get_sales_summary", """
                {"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-02T16:00:00.000Z","time_zone":"Asia/Shanghai"}
                """, null, status, pending ? null : "DATA_SERVICE_UNAVAILABLE", NOW, pending ? null : NOW, pending ? null : 0L);
    }
}
