package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.vo.ExecutionView;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class AgentExecutionStatusService {
    private final AgentExecutionMapper executions;
    private final AgentToolReceiptMapper receipts;
    private final ExecutionRecoveryService recovery;
    private final Clock clock;
    private final TransactionTemplate reads;

    public AgentExecutionStatusService(AgentExecutionMapper executions, AgentToolReceiptMapper receipts,
                                       ExecutionRecoveryService recovery, Clock clock,
                                       PlatformTransactionManager transactions) {
        this.executions = executions;
        this.receipts = receipts;
        this.recovery = recovery;
        this.clock = clock;
        reads = new TransactionTemplate(transactions);
        reads.setReadOnly(true);
        reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reads.setTimeout(5);
    }

    public ExecutionView status(Long merchantId, Long userId, Long id) {
        long started = System.nanoTime();
        try {
            var snapshot = read(merchantId, userId, id);
            requireBudget(started);
            var row = snapshot.row();
            if (expiredChat(row)) {
                // 首次读事务已结束。交给既有 Recovery 处理锁定资格、条件写入和提交证据。
                recovery.recoverSelected(List.of(
                        new AgentExecutionMapper.Candidate(id, merchantId, userId, row.conversationId(), row.deadlineAt())));
                requireBudget(started);
                snapshot = read(merchantId, userId, id);
                // 全局恢复可能占用轮次，关停也可能拒绝准入。只有读回持久化结果才确认收敛。
                if (expiredChat(snapshot.row())) throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
            }
            requireBudget(started);
            return ExecutionView.from(snapshot.row(), snapshot.toolNames());
        } catch (DataAccessException | TransactionException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    private Snapshot read(Long merchantId, Long userId, Long id) {
        return reads.execute(transaction -> {
            var row = executions.findStatusByOwner(merchantId, userId, id);
            if (row == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            return new Snapshot(row, receipts.findCompletedNamesByOwner(merchantId, userId, id));
        });
    }

    public ExecutionView readOnlyStatus(Long merchantId, Long userId, Long id) {
        try {
            var snapshot = read(merchantId, userId, id);
            return ExecutionView.from(snapshot.row(), snapshot.toolNames());
        } catch (DataAccessException | TransactionException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    private record Snapshot(AgentExecutionMapper.StatusRow row, List<String> toolNames) { }

    private boolean expiredChat(AgentExecutionMapper.StatusRow row) {
        return "RUNNING".equals(row.status()) && "CHAT_API".equals(row.executionSource())
                && !row.deadlineAt().isAfter(clock.instant());
    }

    private static void requireBudget(long started) {
        if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(5)) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }
}
