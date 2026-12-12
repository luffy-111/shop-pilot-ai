package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.config.ExecutionConfig;
import com.shoppilot.backend.context.ContextSalesPermit;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper.Receipt;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** 只有原始认领事务的调用者可以执行统计，返回值来自 Java 已提交的工具回执。 */
@Service
public class SalesSummaryToolService {
    private static final String TOOL = "get_sales_summary";

    private final AnalyticsService analytics;
    private final JsonMapper json;
    private final InternalToolReceiptExecutor executor;
    private ContextSalesPermit contextPermit;

    @org.springframework.beans.factory.annotation.Autowired
    void contextPermit(ContextSalesPermit permit) {
        this.contextPermit = permit;
    }

    public SalesSummaryToolService(ConversationMapper conversations, AgentExecutionMapper executions,
            AgentToolReceiptMapper receipts, ExecutionGrantService grants, AnalyticsService analytics, Clock clock,
            JsonMapper json, PlatformTransactionManager manager) {
        this.analytics = analytics;
        this.json = json;
        this.executor = new InternalToolReceiptExecutor(conversations, executions, receipts, grants, clock, json, manager);
    }

    public SalesSummaryView execute(AuthorizedExecution scope, String rawGrant, String toolCallId, StatisticsQuery query) {
        return execute(scope, rawGrant, toolCallId, query, null);
    }

    public SalesSummaryView execute(AuthorizedExecution scope, String rawGrant, String toolCallId, StatisticsQuery query,
                                    String attempt) {
        var interval = StatisticsIntervalView.from(query);
        String arguments = json.writeValueAsString(Map.of("start_time", interval.startTime(),
                "end_time", interval.endTime(), "time_zone", interval.timeZone()));
        Runnable validatePermit = () -> {
            if (scope.contextBound() || attempt != null) {
                if (contextPermit == null) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
                contextPermit.verifyLocked(scope, attempt, toolCallId, query);
            }
        };
        return executor.execute(
                scope, rawGrant, TOOL, "sales.read", toolCallId, arguments, validatePermit,
                () -> analytics.salesSummary(scope.identity().merchantId(), query),
                SalesSummaryView.class
        );
    }
}
