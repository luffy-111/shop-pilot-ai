package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.OrderListQuery;
import com.shoppilot.backend.entity.Order;
import com.shoppilot.backend.entity.OrderItem;
import com.shoppilot.backend.entity.Refund;
import com.shoppilot.backend.mapper.OrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OrderServiceTests {
    private final OrderMapper orders = mock(OrderMapper.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final TransactionStatus transaction = mock(TransactionStatus.class);
    private final OrderService service = new OrderService(orders, manager);
    private final OrderListQuery query = OrderListQuery.parse("2", "2", null, null, null, null);
    private static final Instant NOW = Instant.parse("2026-11-08T00:00:00.000Z");
    private final Order order = new Order(1L, 1L, "O1", "PAID", new BigDecimal("100.00"), new BigDecimal("100.00"),
            NOW, NOW, null, null, NOW, NOW);

    @BeforeEach
    void initialize() {
        when(manager.getTransaction(any())).thenAnswer(invocation -> {
            TransactionDefinition definition = invocation.getArgument(0);
            assertThat(definition.isReadOnly()).isTrue();
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return transaction;
        });
        when(orders.findById(1L, 1L)).thenReturn(order);
        when(orders.findItems(1L, 1L)).thenReturn(List.of());
        when(orders.findRefunds(1L, 1L)).thenReturn(List.of());
    }

    @Test
    void listCountsAndFetchesWithinOneReadTransaction() {
        when(orders.count(1L, query)).thenReturn(5L);
        when(orders.findPage(1L, query, 2L)).thenReturn(List.of(order));
        var page = service.list(1L, query);
        assertThat(page.total()).isEqualTo("5");
        assertThat(page.page()).isEqualTo(2);
        var sequence = inOrder(manager, orders);
        sequence.verify(manager).getTransaction(any());
        sequence.verify(orders).count(1L, query);
        sequence.verify(orders).findPage(1L, query, 2L);
        sequence.verify(manager).commit(transaction);
        verifyNoMoreInteractions(orders);
    }

    @Test
    void emptyListsAreSuccessfulAndNoChildrenAreFetchedForList() {
        when(orders.findPage(1L, query, 2L)).thenReturn(List.of());
        assertThat(service.list(1L, query).items()).isEmpty();
        verify(orders).count(1L, query);
        verify(orders).findPage(1L, query, 2L);
        verifyNoMoreInteractions(orders);
    }

    @Test
    void absentOrForeignOrderStopsAfterFirstQueryAndRollsBackReadTransaction() {
        when(orders.findById(1L, 1L)).thenReturn(null);
        expect(() -> service.detail(1L, 1L), ErrorCode.RESOURCE_NOT_FOUND);
        verify(orders).findById(1L, 1L);
        verifyNoMoreInteractions(orders);
        verify(manager).rollback(transaction);
    }

    @Test
    void existingOrderWithNoDetailsReturnsTwoEmptyArrays() {
        var result = service.detail(1L, 1L);
        assertThat(result.items()).isEmpty();
        assertThat(result.refunds()).isEmpty();
        verify(orders).findById(1L, 1L);
        verify(orders).findItems(1L, 1L);
        verify(orders).findRefunds(1L, 1L);
        verifyNoMoreInteractions(orders);
        verify(manager).commit(transaction);
    }

    @Test
    void snapshotsAndOriginalPaidAmountAreNeverRecomputed() {
        when(orders.findItems(1L, 1L)).thenReturn(List.of(new OrderItem(Long.MAX_VALUE, 1L, 1L, 4294967295L,
                Long.MAX_VALUE, "历史名称", new BigDecimal("30.00"), 4294967295L, new BigDecimal("7.00"), NOW, NOW)));
        when(orders.findRefunds(1L, 1L)).thenReturn(List.of(new Refund(5L, 1L, 1L, "R1", "FAILED",
                new BigDecimal("1.00"), null, "业务失败", NOW, null, NOW, NOW)));
        var result = service.detail(1L, 1L);
        assertThat(result.order().paidAmount()).isEqualTo("100.00");
        assertThat(result.order().paidAt()).isEqualTo("2026-11-08T00:00:00.000Z");
        assertThat(result.order().completedAt()).isNull();
        assertThat(result.items().get(0).id()).isEqualTo("9223372036854775807");
        assertThat(result.items().get(0).quantity()).isEqualTo(4294967295L);
        assertThat(result.items().get(0).lineAmount()).isEqualTo("7.00");
        assertThat(result.refunds().get(0).succeededAt()).isNull();
        assertThat(result.refunds().get(0).reason()).isNull();
    }

    @Test
    void queryFailureRollsBackAndUses503() {
        when(orders.count(1L, query)).thenThrow(new DataAccessResourceFailureException("不可用"));
        expect(() -> service.list(1L, query), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager).rollback(transaction);
    }

    @Test
    void transactionStartAndCommitFailuresAre503() {
        doThrow(new CannotCreateTransactionException("开启失败")).when(manager).getTransaction(any());
        expect(() -> service.detail(1L, 1L), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verifyNoInteractions(orders);
        doReturn(transaction).when(manager).getTransaction(any());
        doThrow(new TransactionSystemException("提交失败")).when(manager).commit(transaction);
        expect(() -> service.detail(1L, 1L), ErrorCode.DATA_SERVICE_UNAVAILABLE);
    }

    private void expect(Runnable action, ErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }
}
