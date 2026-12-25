package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentModelDispatchMapper;
import com.shoppilot.backend.mapper.AgentModelDispatchMapper.DispatchRow;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ModelDispatchGuardServiceTests {
    private static final Instant NOW = Instant.parse("2026-12-23T12:00:00.000Z");
    private static final Instant DEADLINE = Instant.parse("2026-12-23T12:00:45.000Z");
    private static final String GRANT = "G".repeat(43);
    private static final String REQ_ID = "11111111-1111-4111-8111-111111111111";

    private ConversationMapper conversations;
    private AgentExecutionMapper executions;
    private AgentModelDispatchMapper dispatches;
    private DemoPolicy demo;
    private ExecutionGrantService grants;
    private ModelDispatchGuardService service;
    private AuthorizedExecution scope;
    private Map<Integer, DispatchRow> store;
    private long nextId;

    @BeforeEach
    void setUp() {
        conversations = mock(ConversationMapper.class);
        executions = mock(AgentExecutionMapper.class);
        dispatches = mock(AgentModelDispatchMapper.class);
        demo = mock(DemoPolicy.class);
        grants = mock(ExecutionGrantService.class);
        store = new HashMap<>();
        nextId = 1L;

        var session = new LoginSessionService.SessionIdentity("auth:session:" + "a".repeat(64), "v", 20L, 10L, "MERCHANT_ADMIN");
        var identity = new ExecutionIdentity(10L, 20L, session);
        scope = new AuthorizedExecution(identity, 100L, 30L, REQ_ID, DEADLINE);

        Conversation conv = new Conversation();
        conv.setId(30L);
        when(conversations.lockOwned(10L, 20L, 30L)).thenReturn(conv);

        AgentExecution exec = new AgentExecution();
        exec.setId(100L);
        exec.setMerchantId(10L);
        exec.setUserId(20L);
        exec.setConversationId(30L);
        exec.setRequestId(REQ_ID);
        exec.setExecutionSource("CHAT_API");
        exec.setStatus("RUNNING");
        exec.setDeadlineAt(DEADLINE);
        when(executions.lockOwned(10L, 20L, 30L, 100L)).thenReturn(exec);

        when(grants.verifyModelDispatch(GRANT, REQ_ID)).thenReturn(scope);
        when(demo.limits(10L, 20L, 100L)).thenReturn(new DemoPolicy.Limits(4, 2));

        when(dispatches.countBlockingDispatches(100L)).thenAnswer(inv ->
                (int) store.values().stream()
                        .filter(r -> "DISPATCHED".equals(r.dispatchStatus()) || "BILLING_UNKNOWN".equals(r.dispatchStatus()))
                        .count());
        when(dispatches.countClaims(100L)).thenAnswer(inv -> store.size());
        when(dispatches.lastCallSeq(100L)).thenAnswer(inv ->
                store.keySet().stream().max(Comparator.naturalOrder()).orElse(0));
        when(dispatches.lastTransportSeq(100L)).thenAnswer(inv ->
                store.values().stream().map(DispatchRow::transportDispatchSeq).filter(v -> v != null)
                        .max(Comparator.naturalOrder()).orElse(0));
        when(dispatches.findIdBySeq(eq(100L), anyInt())).thenAnswer(inv -> {
            DispatchRow row = store.get((Integer) inv.getArgument(1));
            return row == null ? null : row.id();
        });
        when(dispatches.findByExecution(100L)).thenAnswer(inv ->
                store.values().stream().sorted(Comparator.comparing(DispatchRow::callSeq)).toList());
        when(dispatches.lockBySeq(eq(100L), anyInt())).thenAnswer(inv -> store.get((Integer) inv.getArgument(1)));
        when(dispatches.insertClaim(eq(100L), anyInt(), anyString(), anyString(), any(Instant.class))).thenAnswer(inv -> {
            int seq = inv.getArgument(1);
            if (store.containsKey(seq)) return 0;
            store.put(seq, new DispatchRow(
                    nextId++, 100L, seq, inv.getArgument(2), inv.getArgument(3),
                    "NOT_DISPATCHED", false, null, false, false, null, null, null,
                    inv.getArgument(4), inv.getArgument(4)
            ));
            return 1;
        });
        when(dispatches.suppress(eq(100L), anyInt(), anyString(), any(Instant.class))).thenAnswer(inv -> {
            int seq = inv.getArgument(1);
            var row = store.get(seq);
            if (!"NOT_DISPATCHED".equals(row.dispatchStatus()) || !row.claimToken().equals(inv.getArgument(2))) return 0;
            store.put(seq, new DispatchRow(row.id(), 100L, seq, row.stage(), row.claimToken(), "SUPPRESSED",
                    false, null, false, false, null, null, row.errorCode(), row.claimedAt(), inv.getArgument(3)));
            return 1;
        });
        when(dispatches.markDispatched(eq(100L), anyInt(), anyString(), anyInt(), any(Instant.class))).thenAnswer(inv -> {
            int seq = inv.getArgument(1);
            String token = inv.getArgument(2);
            DispatchRow row = store.get(seq);
            if (row == null || !token.equals(row.claimToken()) || !"NOT_DISPATCHED".equals(row.dispatchStatus())) return 0;
            store.put(seq, new DispatchRow(
                    row.id(), 100L, seq, row.stage(), token, "DISPATCHED", true,
                    inv.getArgument(3), false, false, null, null, null, row.claimedAt(), inv.getArgument(4)
            ));
            return 1;
        });
        when(dispatches.markUsageVerified(eq(100L), anyInt(), anyString(), anyInt(), anyInt(), any(Instant.class))).thenAnswer(inv -> {
            int seq = inv.getArgument(1);
            String token = inv.getArgument(2);
            DispatchRow row = store.get(seq);
            if (row == null || !token.equals(row.claimToken()) || !"DISPATCHED".equals(row.dispatchStatus())) return 0;
            store.put(seq, new DispatchRow(
                    row.id(), 100L, seq, row.stage(), token, "USAGE_VERIFIED", true,
                    row.transportDispatchSeq(), true, false, inv.getArgument(3), inv.getArgument(4), null,
                    row.claimedAt(), inv.getArgument(5)
            ));
            return 1;
        });
        when(dispatches.markBillingUnknown(eq(100L), anyInt(), anyString(), any(), any(), any(), any(Instant.class))).thenAnswer(inv -> {
            int seq = inv.getArgument(1);
            String token = inv.getArgument(2);
            DispatchRow row = store.get(seq);
            if (row == null || !token.equals(row.claimToken()) || !"DISPATCHED".equals(row.dispatchStatus())) return 0;
            store.put(seq, new DispatchRow(
                    row.id(), 100L, seq, row.stage(), token, "BILLING_UNKNOWN", true,
                    row.transportDispatchSeq(), false, true, inv.getArgument(3), inv.getArgument(4), inv.getArgument(5),
                    row.claimedAt(), inv.getArgument(6)
            ));
            return 1;
        });
        when(dispatches.markNotDispatchedError(eq(100L), anyInt(), anyString(), any(), any(Instant.class))).thenAnswer(inv -> {
            int seq = inv.getArgument(1);
            String token = inv.getArgument(2);
            DispatchRow row = store.get(seq);
            if (row == null || !token.equals(row.claimToken()) || !"NOT_DISPATCHED".equals(row.dispatchStatus())) return 0;
            store.put(seq, new DispatchRow(
                    row.id(), 100L, seq, row.stage(), token, "NOT_DISPATCHED", false,
                    null, false, false, null, null, inv.getArgument(3), row.claimedAt(), inv.getArgument(4)
            ));
            return 1;
        });

        PlatformTransactionManager tx = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) { }
            @Override public void rollback(TransactionStatus status) { }
        };
        service = new ModelDispatchGuardService(
                conversations, executions, dispatches, demo, grants,
                Clock.fixed(NOW, ZoneOffset.UTC), new SecureRandom(), tx
        );
    }

    @Test
    void enforcesDemoLimitFourAndRejectsFifthClaim() {
        for (int i = 1; i <= 4; i++) {
            var claim = service.claim(scope, GRANT, "AGENT", null);
            assertEquals(i, claim.call_seq());
            assertEquals("NOT_DISPATCHED", claim.dispatch_status());
            var dispatched = service.markDispatched(scope, GRANT, claim.call_seq(), claim.claim_token());
            assertEquals(i, dispatched.transport_dispatch_seq());
            assertEquals("DISPATCHED", dispatched.dispatch_status());
            var completed = service.complete(scope, GRANT, claim.call_seq(), claim.claim_token(), "USAGE_VERIFIED", 10, 5, null);
            assertTrue(completed.usage_verified());
            assertFalse(completed.billing_unknown());
        }
        var denied = assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "AGENT", null));
        assertEquals(ErrorCode.EXECUTION_SCOPE_DENIED, denied.getErrorCode());
    }

    @Test
    void rejectsDuplicateRequestedSeqAndNeverRefundsPreflightFailure() {
        var first = service.claim(scope, GRANT, "INTERPRET", 1);
        var dup = assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "INTERPRET", 1));
        assertEquals(ErrorCode.EXECUTION_ALREADY_EXISTS, dup.getErrorCode());

        // 预检失败（未进入 HTTP 传输层）保留 NOT_DISPATCHED，不返还额度，且不误标为 BILLING_UNKNOWN。
        var preflightFail = service.complete(scope, GRANT, 1, first.claim_token(), "NOT_DISPATCHED", null, null, "INVALID_PARAMETERS");
        assertEquals("NOT_DISPATCHED", preflightFail.dispatch_status());
        assertFalse(preflightFail.transport_dispatched());
        assertFalse(preflightFail.billing_unknown());

        // 下一次自动认领必须从 2 开始（1 未返还）。
        var second = service.claim(scope, GRANT, "REVIEW", null);
        assertEquals(2, second.call_seq());
    }

    @Test
    void blocksSubsequentClaimsWhenDispatchedInFlightOrBillingUnknown() {
        var first = service.claim(scope, GRANT, "AGENT", 1);
        service.markDispatched(scope, GRANT, 1, first.claim_token());

        // HTTP 已派发但未收尾（模拟连接中断或 Worker 崩溃）：禁止再次认领或二次派发。
        var blockedInFlight = assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "AGENT", null));
        assertEquals(ErrorCode.EXECUTION_SCOPE_DENIED, blockedInFlight.getErrorCode());
        var doubleDispatch = assertThrows(BusinessException.class,
                () -> service.markDispatched(scope, GRANT, 1, first.claim_token()));
        assertEquals(ErrorCode.EXECUTION_ALREADY_EXISTS, doubleDispatch.getErrorCode());

        // 转为 BILLING_UNKNOWN 后继续封锁后续认领。
        var unknown = service.complete(scope, GRANT, 1, first.claim_token(), "BILLING_UNKNOWN", null, null, "TIMEOUT");
        assertTrue(unknown.billing_unknown());
        assertFalse(unknown.usage_verified());
        var blockedUnknown = assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "AGENT", null));
        assertEquals(ErrorCode.EXECUTION_SCOPE_DENIED, blockedUnknown.getErrorCode());
    }

    @Test
    void embeddingHasAnIndependentSingleSlotAndDoesNotChangeChatSequences() {
        var e = service.claim(scope, GRANT, "EMBEDDING", null);
        assertEquals(0, e.call_seq());
        assertEquals(1, e.limit());
        assertEquals(0, e.remaining_calls());
        assertEquals(ErrorCode.EXECUTION_ALREADY_EXISTS, assertThrows(BusinessException.class,
                () -> service.claim(scope, GRANT, "EMBEDDING", 0)).getErrorCode());
        assertEquals(0, service.markDispatched(scope, GRANT, 0, e.claim_token()).transport_dispatch_seq());
        assertThrows(BusinessException.class, () -> service.markDispatched(scope, GRANT, 0, e.claim_token()));
        service.complete(scope, GRANT, 0, e.claim_token(), "USAGE_VERIFIED", 8192, 0, null);
        for (int i = 1; i <= 4; i++) {
            var chat = service.claim(scope, GRANT, "AGENT", null);
            assertEquals(i, chat.call_seq());
            assertEquals(4 - i, chat.remaining_calls());
            assertEquals(i, service.markDispatched(scope, GRANT, i, chat.claim_token()).transport_dispatch_seq());
            service.complete(scope, GRANT, i, chat.claim_token(), "USAGE_VERIFIED", 10, 5, null);
        }
        assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "AGENT", null));
    }

    @Test
    void embeddingRequiresBoundDemoAndReservedSequence() {
        assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "AGENT", 0));
        assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "EMBEDDING", 1));
        when(demo.limits(10L, 20L, 100L)).thenReturn(null);
        assertEquals(ErrorCode.EXECUTION_SCOPE_DENIED, assertThrows(BusinessException.class,
                () -> service.claim(scope, GRANT, "EMBEDDING", 0)).getErrorCode());
        assertTrue(store.isEmpty());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void crossStageBlockAppliesToClaimsAndAlreadyClaimedLeases(boolean embeddingFirst) {
        var chat = service.claim(scope, GRANT, "AGENT", 1);
        var embedding = service.claim(scope, GRANT, "EMBEDDING", 0);
        var first = embeddingFirst ? embedding : chat;
        var second = embeddingFirst ? chat : embedding;
        service.markDispatched(scope, GRANT, first.call_seq(), first.claim_token());
        for (String status : new String[]{"DISPATCHED", "BILLING_UNKNOWN"}) {
            assertEquals(status, store.get(first.call_seq()).dispatchStatus());
            assertEquals(ErrorCode.EXECUTION_SCOPE_DENIED, assertThrows(BusinessException.class,
                    () -> service.claim(scope, GRANT, second.stage(), null)).getErrorCode());
            assertThrows(BusinessException.class, () ->
                    service.markDispatched(scope, GRANT, second.call_seq(), second.claim_token()));
            if (status.equals("DISPATCHED")) {
                service.complete(scope, GRANT, first.call_seq(), first.claim_token(), "BILLING_UNKNOWN", null, null, "TIMEOUT");
            }
        }
    }

    @Test
    void embeddingRequiresStrictUsageAndLiveGrant() {
        var e = service.claim(scope, GRANT, "EMBEDDING", 0);
        service.markDispatched(scope, GRANT, 0, e.claim_token());
        for (Integer[] usage : new Integer[][]{{-1, 0}, {8193, 0}, {null, 0}, {12, 1}, {12, null}}) {
            assertThrows(BusinessException.class, () -> service.complete(scope, GRANT, 0, e.claim_token(),
                    "USAGE_VERIFIED", usage[0], usage[1], null));
        }
        assertTrue(service.complete(scope, GRANT, 0, e.claim_token(), "USAGE_VERIFIED", 0, 0, null).usage_verified());
    }

    @Test
    void revokedGrantCannotObtainEmbeddingLease() {
        when(grants.verifyModelDispatch(GRANT, REQ_ID)).thenThrow(new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID));
        assertEquals(ErrorCode.EXECUTION_GRANT_INVALID, assertThrows(BusinessException.class,
                () -> service.claim(scope, GRANT, "EMBEDDING", 0)).getErrorCode());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void winnerCompletesBeforeFirstLoserAttempt(boolean embeddingWins) {
        var chat = service.claim(scope, GRANT, "AGENT", 1);
        var embedding = service.claim(scope, GRANT, "EMBEDDING", 0);
        var winner = embeddingWins ? embedding : chat;
        var loser = embeddingWins ? chat : embedding;
        service.markDispatched(scope, GRANT, winner.call_seq(), winner.claim_token());
        var row = store.get(loser.call_seq());
        assertEquals("SUPPRESSED", row.dispatchStatus());
        assertEquals(loser.claim_token(), row.claimToken());
        assertNull(row.transportDispatchSeq());
        assertNull(row.promptTokens());
        assertNull(row.completionTokens());
        service.complete(scope, GRANT, winner.call_seq(), winner.claim_token(), "USAGE_VERIFIED", 10, 0, null);
        assertEquals(ErrorCode.EXECUTION_SCOPE_DENIED, assertThrows(BusinessException.class, () ->
                service.markDispatched(scope, GRANT, loser.call_seq(), loser.claim_token())).getErrorCode());
        assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, loser.stage(), loser.call_seq()));
        for (String status : ModelDispatchGuardService.VALID_COMPLETE_STATUSES) {
            assertThrows(BusinessException.class, () -> service.complete(scope, GRANT, loser.call_seq(),
                    loser.claim_token(), status, 1, 0, null));
        }
        assertEquals(row, store.get(loser.call_seq()));
        for (int seq = 2; seq <= 4; seq++) {
            var next = service.claim(scope, GRANT, "AGENT", null);
            assertEquals(seq, next.call_seq());
            assertEquals(4 - seq, next.remaining_calls());
            var lease = service.markDispatched(scope, GRANT, seq, next.claim_token());
            assertEquals(embeddingWins ? seq - 1 : seq, lease.transport_dispatch_seq());
            service.complete(scope, GRANT, seq, next.claim_token(), "USAGE_VERIFIED", 10, 1, null);
        }
        assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "AGENT", null));
    }

    @Test
    void failedSuppressionCannotIssueLease() {
        var chat = service.claim(scope, GRANT, "AGENT", 1);
        service.claim(scope, GRANT, "EMBEDDING", 0);
        doReturn(0).when(dispatches).suppress(eq(100L), eq(0), anyString(), any(Instant.class));
        assertThrows(BusinessException.class, () -> service.markDispatched(scope, GRANT, 1, chat.claim_token()));
        verify(dispatches, never()).markDispatched(anyLong(), anyInt(), anyString(), anyInt(), any(Instant.class));
    }

    @Test
    void ordinaryMerchantUsesGlobalLimitSix() {
        when(demo.limits(10L, 20L, 100L)).thenReturn(null);
        for (int i = 1; i <= 6; i++) {
            var claim = service.claim(scope, GRANT, "AGENT", null);
            assertEquals(i, claim.call_seq());
            assertEquals(6, claim.limit());
            service.markDispatched(scope, GRANT, i, claim.claim_token());
            service.complete(scope, GRANT, i, claim.claim_token(), "USAGE_VERIFIED", 10, 5, null);
        }
        var seventh = assertThrows(BusinessException.class, () -> service.claim(scope, GRANT, "AGENT", null));
        assertEquals(ErrorCode.EXECUTION_SCOPE_DENIED, seventh.getErrorCode());
    }
}
