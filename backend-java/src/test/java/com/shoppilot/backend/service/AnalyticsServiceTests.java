package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.mapper.AnalyticsMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.*;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AnalyticsServiceTests {
    private final AnalyticsMapper mapper = mock(AnalyticsMapper.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final TransactionStatus transaction = mock(TransactionStatus.class);
    private final AnalyticsService service = new AnalyticsService(mapper, manager);
    private final StatisticsQuery query = new StatisticsQuery(Instant.parse("2026-10-31T16:00:00Z"), Instant.parse("2026-11-03T16:00:00Z"));

    @BeforeEach
    void initialize() {
        when(manager.getTransaction(any())).thenAnswer(call -> {
            TransactionDefinition definition = call.getArgument(0);
            assertThat(definition.isReadOnly()).isTrue();
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getTimeout()).isEqualTo(5);
            return transaction;
        });
        when(mapper.dailySales(1L, query)).thenReturn(List.of());
    }

    @Test
    void oneAggregateProvidesTotalsAndSortedShanghaiDatesWithGapsFilled() {
        when(mapper.dailySales(1L, query)).thenReturn(List.of(row("2026-11-03", "0.00", "1"), row("2026-11-01", "100.00", "2")));
        var result = service.salesSummary(1L, query);
        assertThat(result.salesAmount()).isEqualTo("100.00");
        assertThat(result.paidOrderCount()).isEqualTo("3");
        assertThat(result.hasData()).isTrue();
        assertThat(result.daily()).extracting("businessDate").containsExactly("2026-11-01", "2026-11-02", "2026-11-03");
        assertThat(result.daily()).extracting("paidOrderCount").containsExactly("2", "0", "1");
        assertThat(result.daily().get(1).salesAmount()).isEqualTo("0.00");
        assertThat(result.interval().endTime()).isEqualTo("2026-11-03T16:00:00.000Z");
        verify(mapper).dailySales(1L, query);
        verifyNoMoreInteractions(mapper);
        verify(manager).commit(transaction);
    }

    @Test
    void emptySuccessStillContainsAllIntersectingDates() {
        var result = service.salesSummary(1L, query);
        assertThat(result.hasData()).isFalse();
        assertThat(result.salesAmount()).isEqualTo("0.00");
        assertThat(result.paidOrderCount()).isEqualTo("0");
        assertThat(result.daily()).hasSize(3).allSatisfy(day -> {
            assertThat(day.salesAmount()).isEqualTo("0.00");
            assertThat(day.paidOrderCount()).isEqualTo("0");
        });
    }

    @Test
    void zeroPaidOrderIsDataAndLargeTotalsAreNotClampedToOneRowLimits() {
        when(mapper.dailySales(1L, query)).thenReturn(List.of(row("2026-11-01", "0.00", "1")));
        assertThat(service.salesSummary(1L, query).hasData()).isTrue();
        when(mapper.dailySales(1L, query)).thenReturn(List.of(row("2026-11-01", "19999999999.98", "9007199254740993")));
        var result = service.salesSummary(1L, query);
        assertThat(result.salesAmount()).isEqualTo("19999999999.98");
        assertThat(result.paidOrderCount()).isEqualTo("9007199254740993");
    }

    @Test
    void partialDaysAreIncludedButAnExclusiveMidnightIsNot() {
        var partial = new StatisticsQuery(Instant.parse("2026-11-01T04:00:00Z"), Instant.parse("2026-11-02T04:00:00Z"));
        when(mapper.dailySales(1L, partial)).thenReturn(List.of());
        assertThat(service.salesSummary(1L, partial).daily()).extracting("businessDate").containsExactly("2026-11-01", "2026-11-02");
    }

    @Test
    void conversionFailureCannotBecomeAnEmptyResult() {
        when(mapper.dailySales(1L, query)).thenReturn(List.of(new AnalyticsMapper.DailySales(null, BigDecimal.ONE, BigInteger.ONE)));
        expect(() -> service.salesSummary(1L, query), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager).rollback(transaction);
    }

    @Test
    void onlyTimeoutsBecome504AndOtherResourceFailuresRemain503() {
        for (RuntimeException fault : List.of(new QueryTimeoutException("查询超时"), new TransactionTimedOutException("事务超时"))) {
            doThrow(fault).when(mapper).dailySales(1L, query);
            expect(() -> service.salesSummary(1L, query), ErrorCode.TOOL_TIMEOUT);
        }
        for (RuntimeException fault : List.of(new DataAccessResourceFailureException("不可用"), new TransientDataAccessResourceException("暂不可用"))) {
            doThrow(fault).when(mapper).dailySales(1L, query);
            expect(() -> service.salesSummary(1L, query), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    @Test
    void transactionFailuresRemain503AndProgrammingErrorsAreNotDisguised() {
        doThrow(new CannotCreateTransactionException("连接失败")).when(manager).getTransaction(any());
        expect(() -> service.salesSummary(1L, query), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        doReturn(transaction).when(manager).getTransaction(any());
        doThrow(new TransactionSystemException("提交失败")).when(manager).commit(transaction);
        expect(() -> service.salesSummary(1L, query), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        doNothing().when(manager).commit(transaction);
        doThrow(new IllegalStateException("程序错误")).when(mapper).dailySales(1L, query);
        assertThatThrownBy(() -> service.salesSummary(1L, query)).isInstanceOf(IllegalStateException.class);
    }

    private AnalyticsMapper.DailySales row(String date, String amount, String count) {
        return new AnalyticsMapper.DailySales(LocalDate.parse(date), new BigDecimal(amount), new BigInteger(count));
    }

    private void expect(Runnable action, ErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }
}
