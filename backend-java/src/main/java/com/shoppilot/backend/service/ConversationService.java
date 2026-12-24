package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.CreateConversationRequest;
import com.shoppilot.backend.dto.ConversationListQuery;
import com.shoppilot.backend.dto.MessageListQuery;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.vo.ConversationView;
import com.shoppilot.backend.vo.PageView;
import com.shoppilot.backend.vo.MessageHistoryView;
import com.shoppilot.backend.vo.MessageView;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class ConversationService {
    private final ConversationMapper conversations;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;
    private final JsonMapper json;

    public ConversationService(ConversationMapper conversations, PlatformTransactionManager transactionManager, JsonMapper json) {
        this.conversations = conversations;
        this.json = json;
        writes = new TransactionTemplate(transactionManager);
        writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // 事务剩余时间会传给 MyBatis/JDBC；不能将此设置解释为提交或整个 HTTP 请求的硬截止。
        writes.setTimeout(5);
        // 列表采用独立快照，不能改变创建会话的写事务配置。
        reads = new TransactionTemplate(transactionManager);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reads.setTimeout(5);
    }

    public MessageHistoryView messages(Long merchantId, Long userId, Long conversationId, MessageListQuery query) {
        long started = System.nanoTime();
        try {
            var result = reads.execute(status -> {
                requireBudget(started);
                var conversation = conversations.findOwnedById(merchantId, userId, conversationId);
                requireBudget(started);
                if (conversation == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
                var rows = conversations.findMessagesByOwner(merchantId, userId, conversationId, query.beforeSeqNo(), query.fetchLimit());
                requireBudget(started);
                boolean hasMore = rows.size() > query.pageSize();
                int count = Math.min(rows.size(), query.pageSize());
                var items = new ArrayList<MessageView>(count);
                // SQL 先取最新消息；移除额外探测行后，公开列表始终按序号升序。
                for (int index = count - 1; index >= 0; index--) items.add(MessageView.from(rows.get(index), json));
                String next = hasMore ? items.get(0).seqNo() : null;
                requireBudget(started);
                return new MessageHistoryView(List.copyOf(items), query.pageSize(), hasMore, next);
            });
            requireBudget(started);
            return result;
        } catch (DataAccessResourceFailureException | TransientDataAccessException | TransactionException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    public PageView<ConversationView> list(Long merchantId, Long userId, ConversationListQuery query) {
        long started = System.nanoTime();
        try {
            var result = reads.execute(status -> {
                requireBudget(started);
                long total = conversations.countByOwner(merchantId, userId);
                requireBudget(started);
                var items = conversations.findPageByOwner(merchantId, userId, query.pageSize(), query.offset())
                        .stream().map(ConversationView::from).toList();
                requireBudget(started);
                return new PageView<>(items, query.page(), query.pageSize(), Long.toString(total));
            });
            requireBudget(started);
            return result;
        } catch (DataAccessResourceFailureException | TransientDataAccessException | TransactionException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    public PageView<ConversationView> listVisitor(Long merchantId, Long userId, ConversationListQuery query,
                                                  java.util.Set<Long> ids) {
        // 只绑定已提交的会话。空集合和旧共享历史都不回退到账号级查询。
        if (ids.isEmpty()) {
            return new PageView<>(List.of(), query.page(), query.pageSize(), "0");
        }
        long started = System.nanoTime();
        try {
            var result = reads.execute(status -> {
                requireBudget(started);
                var items = conversations.findVisitorPage(merchantId, userId, ids, query.pageSize(), query.offset())
                        .stream().map(ConversationView::from).toList();
                requireBudget(started);
                return new PageView<>(items, query.page(), query.pageSize(), Integer.toString(ids.size()));
            });
            requireBudget(started);
            return result;
        } catch (DataAccessResourceFailureException | TransientDataAccessException | TransactionException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    public ConversationView create(Long merchantId, Long userId, CreateConversationRequest request) {
        long started = System.nanoTime();
        String title = request.normalizedTitle();
        try {
            var result = writes.execute(status -> {
                requireBudget(started);
                var conversation = new Conversation();
                conversation.setMerchantId(merchantId);
                conversation.setUserId(userId);
                conversation.setTitle(title);
                if (conversations.insert(conversation) != 1 || conversation.getId() == null || conversation.getId() <= 0) {
                    throw new BusinessException(ErrorCode.INTERNAL_ERROR);
                }
                requireBudget(started);
                var stored = conversations.findOwnedById(merchantId, userId, conversation.getId());
                if (stored == null) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
                requireBudget(started);
                return ConversationView.from(stored);
            });
            // 提交可能已经完成；超预算只报失败，不能删除已提交记录或自动重试。
            requireBudget(started);
            return result;
        } catch (DataAccessResourceFailureException | TransientDataAccessException | TransactionException exception) {
            // 提交结果可能不确定，只报告依赖故障，不自动重试或承诺会话未创建。
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    private void requireBudget(long started) {
        if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(5)) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }
}
