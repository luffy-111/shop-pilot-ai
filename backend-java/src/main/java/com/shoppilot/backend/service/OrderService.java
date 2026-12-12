package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.OrderListQuery;
import com.shoppilot.backend.mapper.OrderMapper;
import com.shoppilot.backend.vo.OrderDetailView;
import com.shoppilot.backend.vo.OrderItemView;
import com.shoppilot.backend.vo.OrderView;
import com.shoppilot.backend.vo.PageView;
import com.shoppilot.backend.vo.RefundView;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.function.Supplier;

@Service
public class OrderService {
    private final OrderMapper orders;
    private final TransactionTemplate reads;

    public OrderService(OrderMapper orders, PlatformTransactionManager transactionManager) {
        this.orders = orders;
        // 订单专用模板，不引用认证模板，也不加入调用方可能存在的写事务。
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public PageView<OrderView> list(Long merchantId, OrderListQuery query) {
        return read(() -> {
            long total = orders.count(merchantId, query);
            var items = orders.findPage(merchantId, query, (query.page() - 1L) * query.pageSize())
                    .stream().map(OrderView::from).toList();
            return new PageView<>(items, query.page(), query.pageSize(), Long.toString(total));
        });
    }

    public OrderDetailView detail(Long merchantId, Long orderId) {
        return read(() -> {
            var order = orders.findById(merchantId, orderId);
            if (order == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            var items = orders.findItems(merchantId, orderId).stream().map(OrderItemView::from).toList();
            var refunds = orders.findRefunds(merchantId, orderId).stream().map(RefundView::from).toList();
            return new OrderDetailView(OrderView.from(order), items, refunds);
        });
    }

    /** 同一只读 REPEATABLE_READ 事务内按商家与订单 ID 查详情；不存在或跨商家统一返回 empty。 */
    public Optional<OrderDetailView> findDetailById(Long merchantId, Long orderId) {
        return read(() -> {
            var order = orders.findById(merchantId, orderId);
            if (order == null) return Optional.empty();
            var items = orders.findItems(merchantId, orderId).stream().map(OrderItemView::from).toList();
            var refunds = orders.findRefunds(merchantId, orderId).stream().map(RefundView::from).toList();
            return Optional.of(new OrderDetailView(OrderView.from(order), items, refunds));
        });
    }

    /** 同一只读 REPEATABLE_READ 事务内按商家与订单号精确查详情；不存在或跨商家统一返回 empty。 */
    public Optional<OrderDetailView> findDetailByOrderNo(Long merchantId, String orderNo) {
        return read(() -> {
            var order = orders.findByOrderNo(merchantId, orderNo);
            if (order == null) return Optional.empty();
            var items = orders.findItems(merchantId, order.id()).stream().map(OrderItemView::from).toList();
            var refunds = orders.findRefunds(merchantId, order.id()).stream().map(RefundView::from).toList();
            return Optional.of(new OrderDetailView(OrderView.from(order), items, refunds));
        });
    }

    private <T> T read(Supplier<T> query) {
        try {
            return reads.execute(status -> query.get());
        } catch (DataAccessResourceFailureException | TransientDataAccessException
                 | CannotCreateTransactionException | TransactionSystemException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }
}
