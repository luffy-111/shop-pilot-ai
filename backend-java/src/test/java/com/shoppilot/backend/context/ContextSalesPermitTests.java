package com.shoppilot.backend.context;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.mapper.TurnContextMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.BindingRow;
import com.shoppilot.backend.mapper.TurnContextMapper.ClarificationRow;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import com.shoppilot.backend.service.LoginSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContextSalesPermitTests {
    private static final Instant ANCHOR = Instant.parse("2026-11-02T15:59:59Z");
    private static final Instant NOW = ANCHOR.plusSeconds(2);
    private static final String ID = "ca4cc4eb-b040-4ffc-939e-afe41f23ad91";
    private static final String REQUEST = "2a608bb5-53df-4f34-b06a-507095045030";
    private static final String CALL = "sales-1";
    private static final Scope OWNER = new Scope(1, 2, 3);
    private final ExecutionIdentity identity = new ExecutionIdentity(1L, 2L,
            new LoginSessionService.SessionIdentity("test:" + "a".repeat(64), "test-session", 2L, 1L, "MERCHANT_ADMIN"));
    private final AuthorizedExecution authorized = new AuthorizedExecution(identity, 9L, 3L, REQUEST, NOW.plusSeconds(90), true);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ConversationMapper conversations = mock(ConversationMapper.class);
    private final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    private final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    private final TurnContextMapper turns = mock(TurnContextMapper.class);
    private final TurnContextService context = mock(TurnContextService.class);
    private final ContextSalesPermit permits = new ContextSalesPermit(conversations, executions, turns, messages,
            JsonMapper.builder().build(), context, Clock.fixed(NOW, ZoneOffset.UTC), transactions);
    private final StatisticsQuery interval = ContextSalesPermit.intervalForAnswer("昨天。", ANCHOR);

    @BeforeEach
    void setup() {
        when(context.enabled()).thenReturn(true);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(conversations.lockOwned(1L, 2L, 3L)).thenReturn(new Conversation());
        var current = new AgentExecution();
        current.setExecutionSource("CHAT_API");
        current.setStatus("RUNNING");
        current.setDeadlineAt(authorized.deadlineAt());
        current.setRequestId(REQUEST);
        when(executions.lockOwned(1L, 2L, 3L, 9L)).thenReturn(current);
        var original = new AgentExecution();
        original.setExecutionSource("CHAT_API");
        original.setStatus("CLARIFY_REQUIRED");
        when(executions.findOwned(1L, 2L, 3L, 7L)).thenReturn(original);
        when(turns.lockClarification(OWNER, ID)).thenReturn(new ClarificationRow(ID, "CLAIMED", 2, 7, 1, 0,
                NOW.plusSeconds(180), 9L, "[\"TIME_RANGE\"]",
                "{\"metrics\":[\"GROSS_SALES_AMOUNT\"],\"interval\":null,\"basis\":\"PAID_AT_GROSS\"}", 71, 7, 72));
        when(messages.findRole(1L, 3L, 7L, "USER")).thenReturn(message(71L, 7L, 5L, "帮我查销售额"));
        when(messages.findRole(1L, 3L, 9L, "USER")).thenReturn(message(91L, 9L, 7L, "昨天"));
        when(turns.lockBinding(OWNER, 9)).thenReturn(binding(null, null));
    }

    @Test
    void permitIsReturnedAfterCommitAndP02RejectsChangedArgumentsCallOrAttempt() {
        var pending = new AtomicReference<BindingRow>();
        when(turns.markDispatch(eq(OWNER), eq(9L), eq("SALES_SUMMARY"), anyString(), any(), eq(NOW))).thenAnswer(call -> {
            pending.set(binding(call.getArgument(3), call.getArgument(4)));
            return 1;
        });
        doAnswer(call -> {
            when(turns.lockBinding(OWNER, 9)).thenReturn(pending.get());
            return null;
        }).when(transactions).commit(any());
        var attempt = permits.authorize(authorized, CALL, interval);
        verify(transactions).commit(any());
        assertThat(interval.startTime()).isEqualTo(Instant.parse("2026-10-31T16:00:00Z"));
        assertThat(interval.endTime()).isEqualTo(Instant.parse("2026-11-01T16:00:00Z"));
        permits.verifyLocked(authorized, attempt, CALL, interval);
        assertDenied(() -> permits.authorize(authorized, CALL, interval));
        assertDenied(() -> permits.verifyLocked(authorized, null, CALL, interval));
        assertDenied(() -> permits.verifyLocked(authorized, ID, CALL, interval));
        assertDenied(() -> permits.verifyLocked(authorized, attempt, "replayed-call", interval));
        assertDenied(() -> permits.verifyLocked(authorized, attempt, CALL, ContextSalesPermit.intervalForAnswer("前天", ANCHOR)));
        verify(turns).markDispatch(eq(OWNER), eq(9L), eq("SALES_SUMMARY"), eq(attempt), any(), eq(NOW));
    }

    @Test
    void unknownCommitRequiresDurableReadbackBeforeReleasingPermit() {
        when(turns.markDispatch(eq(OWNER), eq(9L), eq("SALES_SUMMARY"), anyString(), any(), eq(NOW))).thenReturn(1);
        doThrow(new TransactionSystemException("lost reply")).when(transactions).commit(any());
        assertThatThrownBy(() -> permits.authorize(authorized, CALL, interval))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.DATA_SERVICE_UNAVAILABLE));
    }

    @Test
    void legacyGrantAndUnprovenOriginalExecutionCannotGetPermit() {
        var legacy = new AuthorizedExecution(identity, 9L, 3L, REQUEST, authorized.deadlineAt());
        permits.verifyLocked(legacy, null, CALL, interval);
        assertDenied(() -> permits.authorize(legacy, CALL, interval));
        when(executions.findOwned(1L, 2L, 3L, 7L)).thenReturn(null);
        assertDenied(() -> permits.authorize(authorized, CALL, interval));
        verify(turns, never()).markDispatch(any(), eq(9L), anyString(), anyString(), any(), eq(NOW));
    }

    private static BindingRow binding(String attempt, byte[] digest) {
        return new BindingRow(9, "ANSWER", 91, 7, ANCHOR, new byte[32], "{}", new byte[32], ID, 1L, 2L,
                attempt == null ? null : "SALES_SUMMARY", attempt, digest, attempt == null ? null : NOW, null);
    }

    private static ChatMessage message(long id, long execution, long sequence, String content) {
        return new ChatMessage(id, 1L, 3L, execution, sequence, "USER", content, "COMPLETE", null, NOW, NOW);
    }

    private static void assertDenied(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.EXECUTION_SCOPE_DENIED));
    }
}
