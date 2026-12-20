package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.B33WireFixture;
import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.agent.sse.SseDecoder;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.BusinessToolRequests.GetOrderDetailRequest;
import com.shoppilot.backend.dto.BusinessToolRequests.GetProductDetailRequest;
import com.shoppilot.backend.dto.BusinessToolRequests.ListOrdersRequest;
import com.shoppilot.backend.dto.BusinessToolRequests.ListProductsRequest;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper.Receipt;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import com.shoppilot.backend.vo.BusinessToolViews.OrderDetailToolView;
import com.shoppilot.backend.vo.BusinessToolViews.ProductListToolView;
import com.shoppilot.backend.vo.OrderDetailView;
import com.shoppilot.backend.vo.OrderItemView;
import com.shoppilot.backend.vo.OrderView;
import com.shoppilot.backend.vo.PageView;
import com.shoppilot.backend.vo.ProductView;
import com.shoppilot.backend.vo.RefundView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Batch 02 专项测试：公共 V003 只读工具执行器、四个商品/订单工具、幂等性、租户隔离、
 * 伪造回执拒绝以及 Java 端确定性中文渲染。
 */
class BusinessReadOnlyToolsTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-12T06:00:00.000Z");
    private static final Instant DEADLINE = NOW.plusSeconds(180);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String REQUEST_ID = B33WireFixture.done().get("requestId").stringValue();
    private static final String GRANT = "g".repeat(43);

    private ConversationMapper conversations;
    private AgentExecutionMapper executions;
    private AgentToolReceiptMapper receipts;
    private ExecutionGrantService grants;
    private final DemoPolicy demo = mock(DemoPolicy.class);
    private ProductService products;
    private OrderService orders;
    private PlatformTransactionManager tx;
    private InternalToolReceiptExecutor executor;
    private BusinessReadOnlyToolService service;
    private Map<String, Receipt> receiptStore;
    private AtomicLong receiptIds;

    private AuthorizedExecution scope(long merchantId, long userId) {
        var identity = new ExecutionIdentity(
                merchantId, userId,
                new LoginSessionService.SessionIdentity("login:" + "a".repeat(64), "{}", userId, merchantId, "MERCHANT_ADMIN"));
        return new AuthorizedExecution(identity, 801L, 701L, REQUEST_ID, DEADLINE);
    }

    @BeforeEach
    void setup() {
        conversations = mock(ConversationMapper.class);
        executions = mock(AgentExecutionMapper.class);
        receipts = mock(AgentToolReceiptMapper.class);
        grants = mock(ExecutionGrantService.class);
        products = mock(ProductService.class);
        orders = mock(OrderService.class);
        tx = mock(PlatformTransactionManager.class);
        receiptStore = new HashMap<>();
        receiptIds = new AtomicLong(100);

        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(conversations.lockOwned(anyLong(), anyLong(), eq(701L))).thenAnswer(inv -> {
            var c = new Conversation();
            c.setId(701L);
            c.setMerchantId(inv.getArgument(0));
            c.setUserId(inv.getArgument(1));
            c.setTitle("test");
            return c;
        });
        when(executions.lockOwned(anyLong(), anyLong(), eq(701L), eq(801L))).thenAnswer(inv -> {
            var e = new AgentExecution();
            e.setId(801L);
            e.setMerchantId(inv.getArgument(0));
            e.setConversationId(701L);
            e.setUserId(inv.getArgument(1));
            e.setRequestId(REQUEST_ID);
            e.setExecutionSource("CHAT_API");
            e.setStatus("RUNNING");
            e.setStartedAt(NOW);
            e.setDeadlineAt(DEADLINE);
            return e;
        });
        when(receipts.findCallId(eq(801L), any())).thenAnswer(inv -> {
            var stored = receiptStore.get(new String(inv.getArgument(1), StandardCharsets.UTF_8));
            return stored == null ? null : stored.id();
        });
        when(receipts.lockCall(eq(801L), any())).thenAnswer(inv ->
                receiptStore.get(new String(inv.getArgument(1), StandardCharsets.UTF_8)));
        when(receipts.lastSequence(801L)).thenAnswer(inv -> receiptStore.size());
        when(receipts.insertPendingTool(eq(801L), any(), anyInt(), anyString(), anyString(), any())).thenAnswer(inv -> {
            String key = new String(inv.getArgument(1), StandardCharsets.UTF_8);
            long id = receiptIds.incrementAndGet();
            receiptStore.put(key, new Receipt(id, inv.getArgument(2), inv.getArgument(3),
                    inv.getArgument(4), null, "PENDING", null, inv.getArgument(5), null, null));
            return 1;
        });
        when(receipts.complete(eq(801L), any(), anyLong(), anyString(), any(), any(), any(), anyLong())).thenAnswer(inv -> {
            String key = new String(inv.getArgument(1), StandardCharsets.UTF_8);
            var prev = receiptStore.get(key);
            if (prev == null || !prev.id().equals(inv.getArgument(2)) || !"PENDING".equals(prev.status())) return 0;
            receiptStore.put(key, new Receipt(prev.id(), prev.sequence(), prev.name(), prev.arguments(),
                    inv.getArgument(4), inv.getArgument(3), inv.getArgument(5), prev.createdAt(),
                    inv.getArgument(6), inv.getArgument(7)));
            return 1;
        });
        executor = new InternalToolReceiptExecutor(conversations, executions, receipts, grants, CLOCK, JSON, tx, demo);
        service = new BusinessReadOnlyToolService(executor, products, orders, JSON);
    }

    @Test
    void failedCallsCountAndReplayDoesNotDispatchAgainAtDemoLimit() {
        var actor = scope(1L, 101L);
        when(demo.limits(1L, 101L, 801L)).thenReturn(new DemoPolicy.Limits(4, 2));
        when(grants.verifyTool(GRANT, REQUEST_ID, "products.read")).thenReturn(actor);
        when(products.list(eq(1L), any())).thenThrow(new BusinessException(ErrorCode.INTERNAL_ERROR));
        for (String id : List.of("a", "b", "a", "c")) {
            var request = new ListProductsRequest(id, null, null, 1, 10).validate();
            assertThatThrownBy(() -> service.listProducts(actor, GRANT, request))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                            .isEqualTo(id.equals("c") ? ErrorCode.PARAM_INVALID : ErrorCode.INTERNAL_ERROR));
        }
        assertThat(receiptStore).hasSize(2);
        verify(products, times(2)).list(eq(1L), any());
    }

    @Test
    void requestValidationEnforcesHardCapsXorAndNoExtraValues() {
        // 分页硬上限 20
        assertThatThrownBy(() -> new ListProductsRequest("c1", null, null, 1, 21).validate())
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID);
        assertThatThrownBy(() -> new ListOrdersRequest("c1", null, null, null, null, 1, 25).validate())
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID);
        // product_id 与 sku 严格互斥且必填其一
        assertThatThrownBy(() -> new GetProductDetailRequest("c1", null, null).validate())
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> new GetProductDetailRequest("c1", "10", "SKU-1").validate())
                .isInstanceOf(BusinessException.class);
        // order_id 与 order_no 严格互斥且必填其一
        assertThatThrownBy(() -> new GetOrderDetailRequest("c1", null, null).validate())
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> new GetOrderDetailRequest("c1", "20", "ORD-1").validate())
                .isInstanceOf(BusinessException.class);
        // list_orders 时间必须成对出现
        assertThatThrownBy(() -> new ListOrdersRequest("c1", "PAID", "2026-12-11T16:00:00.000Z", null, "Asia/Shanghai", 1, 10).validate())
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void listProductsExecutesWithMerchantScopeIdempotencyAndEmptySuccess() {
        var merchant1 = scope(1L, 101L);
        when(grants.verifyTool(GRANT, REQUEST_ID, "products.read")).thenReturn(merchant1);
        var p1 = new ProductView("11", "SKU-APPLE", "红富士苹果", "19.90", "ON_SALE",
                "2026-12-10T00:00:00.000Z", "2026-12-11T00:00:00.000Z");
        when(products.list(eq(1L), any())).thenReturn(new PageView<>(List.of(p1), 1, 10, "1"));

        var req = new ListProductsRequest("call-prod-1", "苹果", "ON_SALE", 1, 10).validate();
        ProductListToolView first = service.listProducts(merchant1, GRANT, req);
        ProductListToolView replay = service.listProducts(merchant1, GRANT, req);

        assertThat(first.hasData()).isTrue();
        assertThat(first.items()).hasSize(1);
        assertThat(first.items().get(0).sku()).isEqualTo("SKU-APPLE");
        assertThat(replay).isEqualTo(first);
        // 幂等重放不会重复查库
        verify(products, times(1)).list(eq(1L), any());

        // 相同 call_id 但篡改参数必须被拒绝
        var tampered = new ListProductsRequest("call-prod-1", "香蕉", "ON_SALE", 1, 10).validate();
        assertThatThrownBy(() -> service.listProducts(merchant1, GRANT, tampered))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID);

        // 空列表属于正常 SUCCEEDED
        when(products.list(eq(1L), any())).thenReturn(new PageView<>(List.of(), 1, 10, "0"));
        var emptyReq = new ListProductsRequest("call-prod-empty", null, null, 1, 10).validate();
        var emptyView = service.listProducts(merchant1, GRANT, emptyReq);
        assertThat(emptyView.hasData()).isFalse();
        assertThat(emptyView.total()).isEqualTo("0");
        String emptyAnswer = BusinessToolAnswerRenderer.render("list_products",
                JSON.valueToTree(emptyReq.canonicalArgs()), JSON.valueToTree(emptyView));
        assertThat(emptyAnswer).isEqualTo("你的店铺目前还没有商品。");
    }

    @Test
    void productAndOrderDetailsEnforceMerchantIsolationAndItemCap() {
        var merchant2 = scope(2L, 201L);
        when(grants.verifyTool(GRANT, REQUEST_ID, "products.read")).thenReturn(merchant2);
        when(grants.verifyTool(GRANT, REQUEST_ID, "orders.read")).thenReturn(merchant2);
        when(products.findDetailBySku(2L, "M1-ONLY-SKU")).thenReturn(Optional.empty());

        var crossProduct = service.getProductDetail(merchant2, GRANT,
                new GetProductDetailRequest("call-p-cross", null, "M1-ONLY-SKU").validate());
        assertThat(crossProduct.found()).isFalse();
        assertThat(crossProduct.product()).isNull();

        // 订单详情超过 50 项明细时确定性截断，且不返回客户 PII
        var manyItems = new ArrayList<OrderItemView>();
        for (int i = 1; i <= 55; i++) {
            manyItems.add(new OrderItemView(String.valueOf(i), (long) i, "100", "测试商品" + i, "10.00", 1L, "10.00"));
        }
        var orderView = new OrderView("900", "ORD-2026-900", "PAID", "550.00", "550.00",
                "2026-12-11T02:00:00.000Z", "2026-12-11T02:01:00.000Z", null, null,
                "2026-12-11T02:00:00.000Z", "2026-12-11T02:01:00.000Z");
        var refundView = new RefundView("700", "REF-1", "SUCCEEDED", "10.00", "协商退款", null,
                "2026-12-11T03:00:00.000Z", "2026-12-11T03:05:00.000Z");
        when(orders.findDetailByOrderNo(2L, "ORD-2026-900"))
                .thenReturn(Optional.of(new OrderDetailView(orderView, manyItems, List.of(refundView))));

        OrderDetailToolView detail = service.getOrderDetail(merchant2, GRANT,
                new GetOrderDetailRequest("call-o-900", null, "ORD-2026-900").validate());
        assertThat(detail.found()).isTrue();
        assertThat(detail.items()).hasSize(50);
        assertThat(detail.itemsTotal()).isEqualTo(55);
        assertThat(detail.itemsTruncated()).isTrue();
        assertThat(detail.refunds()).hasSize(1);

        String rendered = BusinessToolAnswerRenderer.render("get_order_detail",
                JSON.readTree("{\"order_no\":\"ORD-2026-900\"}"), JSON.valueToTree(detail));
        assertThat(rendered).contains("ORD-2026-900", "550.00", "共 55 项", "当前展示前 50 项", "REF-1");
    }

    @Test
    void unauthorizedToolNameIsRejectedByCommonExecutor() {
        var merchant1 = scope(1L, 101L);
        assertThatThrownBy(() -> executor.execute(
                merchant1, GRANT, "delete_product", "products.read", "call-bad", "{}", null, () -> "x", String.class))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(ErrorCode.EXECUTION_SCOPE_DENIED);
    }

    @Test
    void verifierValidatesCommittedBusinessReceiptAndRejectsForgedReceipt() {
        var verifier = new AgentResultEvidenceVerifier(receipts, tx, CLOCK, JSON);
        var identity = scope(1L, 101L).identity();
        var execScope = new AgentFinishService.ExecutionScope(701L, 801L, REQUEST_ID);

        String argsJson = "{\"page\":1,\"size\":10}";
        String resultJson = "{\"items\":[{\"id\":\"11\",\"sku\":\"SKU-1\",\"name\":\"招牌拿铁\",\"price\":\"28.00\",\"currency\":\"CNY\",\"status\":\"ON_SALE\"}],\"page\":1,\"size\":10,\"total\":\"1\",\"has_data\":true}";
        var row = new AgentToolReceiptMapper.EvidenceRow(
                801L, 501L, "prod-1".getBytes(StandardCharsets.UTF_8), 1,
                "list_products", argsJson, "SUCCEEDED", resultJson);
        when(receipts.readEvidence(eq(1L), eq(101L), eq(701L), eq(801L), eq(REQUEST_ID), any(), anyLong()))
                .thenReturn(List.of(row));
        when(receipts.lockCall(eq(801L), eq("prod-1".getBytes(StandardCharsets.UTF_8))))
                .thenReturn(new Receipt(501L, 1, "list_products", argsJson, resultJson, "SUCCEEDED", null, NOW, NOW, 5L));

        var done = validateBusinessToolDone("prod-1", "list_products", argsJson, "已查询");
        var verified = verifier.verify(identity, execScope, DEADLINE, new ResultCollector.RealInput(done, "已查询"), () -> false);
        assertThat(verified).isPresent();
        assertThat(verified.get().answer()).contains("招牌拿铁", "SKU-1", "28.00");

        var prepared = verifier.prepareFinish(identity, execScope, DEADLINE, done);
        assertThat(prepared.validated().content()).contains("招牌拿铁", "在售");
        assertThat(prepared.validated().toolCalls()).contains("list_products", "SKU-1");

        // 伪造回执（数据库无对应记录）必须被 Finish 拒绝
        when(receipts.readEvidence(eq(1L), eq(101L), eq(701L), eq(801L), eq(REQUEST_ID), any(), anyLong()))
                .thenReturn(List.of(new AgentToolReceiptMapper.EvidenceRow(801L, null, null, null, null, null, null, null)));
        assertThatThrownBy(() -> verifier.verify(identity, execScope, DEADLINE, new ResultCollector.RealInput(done, "已查询"), () -> false))
                .isInstanceOf(AgentResultEvidenceVerifier.EvidenceRejected.class);

        // 损坏/篡改的业务回执结构（缺少必需字段或 has_data 与 total 矛盾）必须在 verify() 阶段立即拒绝
        var corruptedRow = new AgentToolReceiptMapper.EvidenceRow(
                801L, 501L, "prod-1".getBytes(StandardCharsets.UTF_8), 1,
                "list_products", argsJson, "SUCCEEDED", "{\"items\":[],\"page\":1,\"size\":10,\"total\":\"5\",\"has_data\":false}");
        when(receipts.readEvidence(eq(1L), eq(101L), eq(701L), eq(801L), eq(REQUEST_ID), any(), anyLong()))
                .thenReturn(List.of(corruptedRow));
        assertThatThrownBy(() -> verifier.verify(identity, execScope, DEADLINE, new ResultCollector.RealInput(done, "已查询"), () -> false))
                .isInstanceOf(AgentResultEvidenceVerifier.EvidenceRejected.class)
                .extracting(e -> ((AgentResultEvidenceVerifier.EvidenceRejected) e).rule())
                .isEqualTo(AgentResultEvidenceVerifier.EvidenceRule.EVIDENCE_MISMATCH);
    }

    @Test
    void paginationWordingDistinguishesOutOfRangeEmptyPageMorePagesAndLastPage() {
        var args = JSON.readTree("{\"page\":2,\"size\":10}");
        // 越界空页（has_data=true 但 items=[]）绝不误报“还没有商品/订单”
        var outOfRangeProducts = JSON.readTree("{\"items\":[],\"page\":2,\"size\":10,\"total\":\"5\",\"has_data\":true}");
        assertThat(BusinessToolAnswerRenderer.render("list_products", args, outOfRangeProducts))
                .isEqualTo("共查询到 5 个商品，第 2 页没有更多数据，请查看更早的页码。");

        var outOfRangeOrders = JSON.readTree("{\"items\":[],\"page\":3,\"size\":10,\"total\":\"12\",\"has_data\":true}");
        assertThat(BusinessToolAnswerRenderer.render("list_orders", args, outOfRangeOrders))
                .isEqualTo("共查询到 12 笔订单，第 3 页没有更多数据，请查看更早的页码。");

        // 还有下一页
        var hasMore = JSON.readTree("{\"items\":[{\"id\":\"1\",\"sku\":\"S1\",\"name\":\"苹果\",\"price\":\"9.90\",\"currency\":\"CNY\",\"status\":\"ON_SALE\"}],\"page\":1,\"size\":1,\"total\":\"3\",\"has_data\":true}");
        assertThat(BusinessToolAnswerRenderer.render("list_products", JSON.readTree("{\"page\":1,\"size\":1}"), hasMore))
                .contains("第 1 页，当前展示第 1-1 个", "还有更多商品，可继续查看第 2 页");

        // 最后一页（page > 1）
        var lastPage = JSON.readTree("{\"items\":[{\"id\":\"2\",\"sku\":\"S2\",\"name\":\"梨\",\"price\":\"8.80\",\"currency\":\"CNY\",\"status\":\"ON_SALE\"}],\"page\":2,\"size\":1,\"total\":\"2\",\"has_data\":true}");
        assertThat(BusinessToolAnswerRenderer.render("list_products", JSON.readTree("{\"page\":2,\"size\":1}"), lastPage))
                .contains("第 2 页，当前展示第 2-2 个", "当前已是最后一页。");

        // 单页全部展示
        var allShown = JSON.readTree("{\"items\":[{\"id\":\"1\",\"sku\":\"S1\",\"name\":\"苹果\",\"price\":\"9.90\",\"currency\":\"CNY\",\"status\":\"ON_SALE\"}],\"page\":1,\"size\":10,\"total\":\"1\",\"has_data\":true}");
        assertThat(BusinessToolAnswerRenderer.render("list_products", JSON.readTree("{\"page\":1,\"size\":10}"), allShown))
                .contains("第 1 页，当前展示第 1-1 个", "已展示全部结果。");
    }

    @Test
    void sseResultReaderAcceptsDeepSeekAndRejectsUnknownProviders() {
        var frame = B33WireFixture.done();
        frame.put("seq", 3);
        var result = (ObjectNode) frame.get("execution_result");
        result.put("model_provider", "deepseek");
        result.put("model_name", "deepseek-flash");
        for (var model : (ArrayNode) result.get("model_usage")) {
            ((ObjectNode) model).put("provider", "deepseek");
            ((ObjectNode) model).put("model", "deepseek-flash");
        }
        var ctx = new EventValidator.TrustedContext(REQUEST_ID, "801", "701");
        var validator = new EventValidator(ctx, true, false);
        validator.validate(new SseDecoder.BusinessFrame("status", B33WireFixture.status(frame).put("seq", 1).toString()));
        validator.validate(new SseDecoder.BusinessFrame("delta", B33WireFixture.header(frame, 2).put("text", "ok").toString()));
        var done = (AgentEvent.Done) validator.validate(new SseDecoder.BusinessFrame("done", frame.toString()));
        validator.endOfInput();
        assertThat(((AgentEvent.RealExecutionResult) done.executionResult()).modelProvider()).isEqualTo("deepseek");

        // 未知厂商必须被协议层拒绝
        result.put("model_provider", "unapproved-vendor");
        for (var model : (ArrayNode) result.get("model_usage")) {
            ((ObjectNode) model).put("provider", "unapproved-vendor");
        }
        var strictValidator = new EventValidator(ctx, true, false);
        strictValidator.validate(new SseDecoder.BusinessFrame("status", B33WireFixture.status(frame).put("seq", 1).toString()));
        strictValidator.validate(new SseDecoder.BusinessFrame("delta", B33WireFixture.header(frame, 2).put("text", "ok").toString()));
        assertThatThrownBy(() -> strictValidator.validate(new SseDecoder.BusinessFrame("done", frame.toString())))
                .isInstanceOf(EventValidator.ProtocolException.class);
    }

    private static AgentEvent.Done validateBusinessToolDone(String callId, String toolName, String argsJson, String deltaText) {
        var frame = B33WireFixture.done();
        frame.put("seq", 3);
        var result = (ObjectNode) frame.get("execution_result");
        var models = (ArrayNode) result.get("model_usage");
        String agentCallId = models.get(0).get("model_call_id").stringValue();
        var tools = (ArrayNode) result.get("tool_calls");
        tools.removeAll();
        var tool = tools.addObject();
        tool.put("tool_call_id", callId);
        tool.put("tool_seq", 1);
        tool.put("tool_name", toolName);
        tool.set("arguments", JSON.readTree(argsJson));
        tool.put("model_call_id", agentCallId);

        var context = new EventValidator.TrustedContext(REQUEST_ID, "801", "701");
        var validator = new EventValidator(context, true, false);
        validator.validate(new SseDecoder.BusinessFrame("status", B33WireFixture.status(frame).put("seq", 1).toString()));
        validator.validate(new SseDecoder.BusinessFrame("delta", B33WireFixture.header(frame, 2).put("text", deltaText).toString()));
        var done = (AgentEvent.Done) validator.validate(new SseDecoder.BusinessFrame("done", frame.toString()));
        validator.endOfInput();
        return done;
    }
}
