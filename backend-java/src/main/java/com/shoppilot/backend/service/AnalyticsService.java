package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TopProductsQuery;
import com.shoppilot.backend.mapper.AnalyticsMapper;
import com.shoppilot.backend.vo.RefundSummaryView;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import com.shoppilot.backend.vo.TopProductsView;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Service
public class AnalyticsService {
    private final AnalyticsMapper analytics;
    private final TransactionTemplate reads;

    public AnalyticsService(AnalyticsMapper analytics, PlatformTransactionManager transactionManager) {
        this.analytics = analytics;
        // 统计专用只读事务，不复用认证写事务，也不加入调用方的写事务。
        reads = new TransactionTemplate(transactionManager);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reads.setTimeout(5);
    }

    public SalesSummaryView salesSummary(Long merchantId, StatisticsQuery query) {
        return read(() -> summarize(query, analytics.dailySales(merchantId, query)));
    }

    public TopProductsView topProducts(Long merchantId, TopProductsQuery query) {
        return read(() -> {
            var rows = analytics.topProducts(merchantId, query);
            var items = new ArrayList<TopProductsView.Item>();
            for (var row : rows) {
                // 不能丢弃异常关联或回退到历史快照，从而返回不完整或错误名称的排行。
                if (row.productName() == null || row.productName().isBlank()) {
                    throw new BusinessException(ErrorCode.INTERNAL_ERROR);
                }
                items.add(new TopProductsView.Item(items.size() + 1, row.productId().toString(),
                        row.productName(), row.quantity().toBigIntegerExact().toString()));
            }
            return new TopProductsView(StatisticsIntervalView.from(query.range()), "PAID_AT_GROSS_QUANTITY",
                    query.topN(), !items.isEmpty(), List.copyOf(items));
        });
    }

    public RefundSummaryView refundSummary(Long merchantId, StatisticsQuery query) {
        return read(() -> {
            var totals = analytics.refundSummary(merchantId, query);
            return new RefundSummaryView(StatisticsIntervalView.from(query), "CNY", "SUCCEEDED_AT",
                    money(totals.refundAmount()), totals.refundCount().toString(),
                    totals.refundedOrderCount().toString(), totals.refundCount().signum() > 0);
        });
    }

    private <T> T read(Supplier<T> query) {
        try {
            return reads.execute(status -> query.get());
        } catch (QueryTimeoutException | TransactionTimedOutException exception) {
            throw new BusinessException(ErrorCode.TOOL_TIMEOUT);
        } catch (DataAccessResourceFailureException | TransientDataAccessException
                 | CannotCreateTransactionException | TransactionSystemException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    private SalesSummaryView summarize(StatisticsQuery query, List<AnalyticsMapper.DailySales> rows) {
        Map<LocalDate, AnalyticsMapper.DailySales> byDate = new HashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        BigInteger count = BigInteger.ZERO;
        for (var row : rows) {
            // 命名时区配置失效时不能将 NULL 日期丢弃，再伪装成成功的零数据。
            if (row.businessDate() == null) throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
            byDate.put(row.businessDate(), row);
            total = total.add(row.salesAmount());
            count = count.add(row.paidOrderCount());
        }
        var daily = new ArrayList<SalesSummaryView.Daily>();
        var date = query.startTime().atZone(StatisticsQuery.BUSINESS_ZONE).toLocalDate();
        while (date.atStartOfDay(StatisticsQuery.BUSINESS_ZONE).toInstant().isBefore(query.endTime())) {
            var row = byDate.get(date);
            daily.add(new SalesSummaryView.Daily(date.toString(), row == null ? "0.00" : money(row.salesAmount()),
                    row == null ? "0" : row.paidOrderCount().toString()));
            date = date.plusDays(1);
        }
        return new SalesSummaryView(StatisticsIntervalView.from(query), "CNY", "PAID_AT_GROSS", money(total),
                count.toString(), count.signum() > 0, List.copyOf(daily));
    }

    private static String money(BigDecimal value) {
        // DECIMAL 快照精确求和不需要中途舍入，最终只补足两位，不缩小聚合金额范围。
        return value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }
}
