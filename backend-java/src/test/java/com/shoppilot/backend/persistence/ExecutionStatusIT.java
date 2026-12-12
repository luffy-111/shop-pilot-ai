package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.AgentExecutionStatusService;
import com.shoppilot.backend.service.ExecutionRecoveryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class ExecutionStatusIT extends ExecutionFixture {
    @Autowired AgentExecutionStatusService statuses;
    @Autowired AgentToolReceiptMapper receipts;

    @DynamicPropertySource
    static void isolateApplication(DynamicPropertyRegistry properties) {
        AuthIntegrationTarget.isolateSpringApplication(properties);
    }

    @Test
    void actualSqlOnlyReturnsTheOwnersExecutionAndAssistantInTheSameSnapshot() {
        var run = start("v16-owned", "不返回正文");
        long id = run.execution().getId();
        var initial = statuses.status(merchant, user, id);
        assertThat(initial.status()).isEqualTo("RUNNING");
        assertThat(initial.assistantMessageId()).isNull();
        assertThat(initial.startedAt()).endsWith("Z");
        assertThat(initial.finishedAt()).isNull();

        var sameMerchant = createActor(false);
        var anotherMerchant = createActor(true);
        expect(() -> statuses.status(sameMerchant.merchantId, sameMerchant.userId, id), ErrorCode.RESOURCE_NOT_FOUND);
        expect(() -> statuses.status(anotherMerchant.merchantId, anotherMerchant.userId, id), ErrorCode.RESOURCE_NOT_FOUND);
        expect(() -> statuses.status(merchant, user, Long.MAX_VALUE), ErrorCode.RESOURCE_NOT_FOUND);

        service.finish(identity, success(id));
        var finished = statuses.status(merchant, user, id);
        var assistant = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
        assertThat(finished.status()).isEqualTo("SUCCEEDED");
        assertThat(finished.assistantMessageId()).isEqualTo(assistant.id().toString());
        assertThat(finished.promptTokens()).isNull();
        assertThat(finished.completionTokens()).isNull();
        assertThat(finished.toolNames()).isEmpty();
        assertThat(executionMapper.findOwned(merchant, user, conversation, id).getRequestId()).isEqualTo(run.execution().getRequestId());
        assertThat(nextMessageSeq()).isEqualTo(3L);
    }

    @Test
    void readsCompletedReceiptsInSequenceAndNeverReturnsAnotherOwnersNames() {
        long id = start("v16-receipts", "执行回执").execution().getId();
        var otherMerchant = createActor(true);
        try {
            insertReceipt(id, "inventory-2", 2, "list_products", "FAILED");
            insertReceipt(id, "order-1", 1, "list_orders", "SUCCEEDED");
            insertReceipt(id, "order-3", 3, "list_orders", "SUCCEEDED");
            insertReceipt(id, "pending-4", 4, "get_product_detail", null);
            assertThat(statuses.status(merchant, user, id).toolNames())
                    .containsExactly("list_orders", "list_products", "list_orders");
            assertThat(statuses.readOnlyStatus(merchant, user, id).toolNames())
                    .containsExactly("list_orders", "list_products", "list_orders");
            assertThat(receipts.findCompletedNamesByOwner(otherMerchant.merchantId, otherMerchant.userId, id)).isEmpty();
            expect(() -> statuses.status(otherMerchant.merchantId, otherMerchant.userId, id), ErrorCode.RESOURCE_NOT_FOUND);
        } finally {
            verifyDatabaseTarget(dataSource, jdbc);
            jdbc.update("DELETE FROM agent_tool_receipt WHERE execution_id = ? AND EXISTS "
                    + "(SELECT 1 FROM agent_execution WHERE id = ? AND merchant_id = ? AND user_id = ?)",
                    id, id, merchant, user);
        }
    }

    private void insertReceipt(long id, String call, int sequence, String toolName, String status) {
        byte[] callId = call.getBytes(StandardCharsets.US_ASCII);
        var now = clock.instant();
        assertThat(receipts.insertPendingTool(id, callId, sequence, toolName, "{}", now)).isEqualTo(1);
        if (status != null) {
            var row = receipts.readCall(id, callId);
            boolean succeeded = status.equals("SUCCEEDED");
            assertThat(receipts.complete(id, callId, row.id(), status, succeeded ? "{}" : null,
                    succeeded ? null : ErrorCode.TOOL_CALL_FAILED.name(), now, 0)).isEqualTo(1);
        }
    }

    @Test
    void accessOnlyConvergesTheRequestedExpiredExecutionWithoutExtraWrites() {
        var run = start("v16-expired", "原问题");
        long id = run.execution().getId();
        long otherConversation = createConversation();
        var other = startIn(otherConversation, "v16-other-candidate", "另一会话");
        expire(id, "CHAT_API");
        expire(other.execution().getId(), "CHAT_API");
        assertThat(redis.hasKey(PREFIX + "reverse:" + id)).isTrue();

        var view = statuses.status(merchant, user, id);
        assertThat(view.status()).isEqualTo("INTERRUPTED");
        assertThat(view.errorCode()).isEqualTo("AGENT_TIMEOUT");
        assertThat(view.assistantMessageId()).isNull();
        assertThat(view.durationMs()).isNull();
        assertThat(statuses.status(merchant, user, id)).isEqualTo(view);
        assertThat(nextMessageSeq()).isEqualTo(2L);
        assertThat(redis.hasKey(PREFIX + "reverse:" + id)).isFalse();
        assertThat(executionMapper.findOwned(merchant, user, otherConversation, other.execution().getId()).getStatus())
                .isEqualTo("RUNNING");
        assertThat(redis.hasKey(PREFIX + "reverse:" + other.execution().getId())).isTrue();
    }

    @Test
    void queryOverlappingFinishReadsTheWinningCommitWithoutReplacingIt() throws Exception {
        long id = start("v16-race", "原问题").execution().getId();
        expire(id, "CHAT_API");
        var candidate = candidate(id);
        var finishClock = Clock.fixed(candidate.deadlineAt().minusMillis(1), ZoneOffset.UTC);
        var finishWritten = new CountDownLatch(1);
        var queryingLock = new CountDownLatch(1);
        var finishMapper = mock(AgentExecutionMapper.class, delegatesTo(executionMapper));
        doAnswer(call -> {
            int changed = executionMapper.finish(call.getArgument(0));
            finishWritten.countDown();
            assertThat(queryingLock.await(4, TimeUnit.SECONDS)).isTrue();
            return changed;
        }).when(finishMapper).finish(any());
        var recoveryConversations = mock(ConversationMapper.class, delegatesTo(conversations));
        doAnswer(call -> {
            queryingLock.countDown();
            return conversations.lockOwned(merchant, user, conversation);
        }).when(recoveryConversations).lockOwned(merchant, user, conversation);
        var finish = new AgentExecutionService(conversations, finishMapper, messageMapper, authentication, grants, finishClock, json, manager);
        var recoveryWrites = new AgentExecutionService(recoveryConversations, executionMapper, messageMapper,
                authentication, grants, clock, json, manager);
        var query = new AgentExecutionStatusService(executionMapper, receipts,
                new ExecutionRecoveryService(executionMapper, recoveryWrites, clock, false), clock, manager);

        var pool = resources.pool(2);
        try {
            var terminal = pool.submit(() -> finish.finish(identity, success(id)));
            assertThat(finishWritten.await(4, TimeUnit.SECONDS)).isTrue();
            var view = pool.submit(() -> query.status(merchant, user, id)).get(8, TimeUnit.SECONDS);
            assertThat(terminal.get(8, TimeUnit.SECONDS).execution().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(view.status()).isEqualTo("SUCCEEDED");
            assertThat(view.assistantMessageId()).isEqualTo(messageMapper.findRole(merchant, conversation, id, "ASSISTANT").id().toString());
            assertThat(nextMessageSeq()).isEqualTo(3L);
            assertThat(executionMapper.findOwned(merchant, user, conversation, id).getErrorCode()).isNull();
        } finally {
            queryingLock.countDown();
            resources.stopWorkers();
        }
    }

    private FinishExecutionCommand success(long id) {
        return new FinishExecutionCommand(conversation, id, "SUCCEEDED", "已提交回答", "COMPLETE",
                null, null, null, "[]", "[]", null, null, null);
    }

    private Long nextMessageSeq() {
        return jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=? AND user_id=?",
                Long.class, conversation, merchant, user);
    }
}
