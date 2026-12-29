package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V1.1 Batch 02 真实组件隔离联验：
 * 真实 Spring Boot + 真实 Python FastAPI/Uvicorn + 真实 MySQL 8.0（shop_pilot_rc_integration_test）+
 * 真实 Redis（DB 15）+ 真实 HTTP SSE + 确定性 Fake Provider（真实 Qwen 请求 = 0）。
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {
                "server.address=127.0.0.1",
                "execution.agent.runtime.enabled=true",
                "execution.agent.worker-mode=real",
                "execution.agent.semantic-mode=llm",
                "execution.agent.catalog-tools.enabled=true"
        }
)
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class, loader = ExecutionV15HttpIT.CoordinatedLoader.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import({Phase09RealV15HttpIT.ProbeConfig.class, V11Batch02CatalogToolsIT.ToolCounter.class})
class V11Batch02CatalogToolsIT extends ExecutionFixture {
    // 锚点时钟为 2026-11-04T08:15:20.123Z（上海时间 2026-11-04 16:15:20），昨天为 2026-11-02T16:00:00Z ~ 2026-11-03T16:00:00Z
    private static final Instant YESTERDAY_PAID = Instant.parse("2026-11-03T02:00:00.000Z");
    private static final Instant TODAY_CREATED = Instant.parse("2026-11-04T03:00:00.000Z");

    static final class ToolCounter extends org.springframework.web.filter.OncePerRequestFilter {
        final java.util.concurrent.atomic.AtomicInteger posts = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request,
                jakarta.servlet.http.HttpServletResponse response, jakarta.servlet.FilterChain chain)
                throws jakarta.servlet.ServletException, java.io.IOException {
            if ("POST".equals(request.getMethod()) && request.getRequestURI().startsWith("/internal/v1/tools/")) {
                posts.incrementAndGet();
            }
            chain.doFilter(request, response);
        }
    }

    @Autowired ToolCounter tools;
    private static boolean ready;
    private static Process peer;
    private static BufferedReader output;
    private static PrintWriter input;

    @LocalServerPort int port;
    @Autowired AgentExecutionRuntime runtime;
    @Autowired InternalServiceAuthenticator internalAuth;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final List<Long> createdRefunds = new ArrayList<>();
    private final List<Long> createdOrderItems = new ArrayList<>();
    private final List<Long> createdOrders = new ArrayList<>();
    private final List<Long> createdProducts = new ArrayList<>();

    private static final String TEST_INCOMING_KEY = "v11-batch02-py-to-java-test-key-" + UUID.randomUUID();
    private static final String TEST_OUTGOING_KEY = "v11-batch02-java-to-py-test-key-" + UUID.randomUUID();

    @DynamicPropertySource
    static void python(DynamicPropertyRegistry registry) throws Exception {
        var root = Path.of("../agent-python").toRealPath();
        var builder = new ProcessBuilder(
                root.resolve(".venv/Scripts/python.exe").toString(), "-B", "tests/v11_batch02_peer.py"
        ).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().keySet().removeIf(key -> key.startsWith("AUTH_TEST_"));
        builder.environment().put("PYTHONPATH", root.toString());
        builder.environment().put("PYTHON_TO_JAVA_SERVICE_KEY", TEST_INCOMING_KEY);
        builder.environment().put("JAVA_TO_PYTHON_SERVICE_KEY", TEST_OUTGOING_KEY);
        ready = false;
        peer = builder.start();
        output = peer.inputReader(StandardCharsets.UTF_8);
        input = new PrintWriter(peer.outputWriter(StandardCharsets.UTF_8), true);
        int bound = Integer.parseInt(readPeer());
        registry.add("execution.agent.base-url", () -> "http://127.0.0.1:" + bound);
        registry.add("execution.service.incoming-key", () -> TEST_INCOMING_KEY);
        registry.add("execution.service.outgoing-key", () -> TEST_OUTGOING_KEY);
    }

    private static String readPeer() throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try { return output.readLine(); }
            catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
        }).get(15, TimeUnit.SECONDS);
    }

    @Override
    @BeforeEach
    void fixtures() {
        verifyTarget(dataSource, jdbc, redis);
        V004SchemaContract.load().verifyBusiness(jdbc, "merchant", "sys_user", "conversation",
                "agent_execution", "chat_message", "agent_tool_receipt", "product", "orders", "order_item", "refund");
        super.fixtures();
    }

    private void connectPeer() throws Exception {
        if (!ready) {
            input.println("http://127.0.0.1:" + port);
            assertThat(readPeer()).isEqualTo("ready");
            ready = true;
        }
    }

    private void assertEmptyOrders(Subject actor) throws Exception {
        int before = tools.posts.get();
        var emptyOrd = chat(actor, actor.conversationId(), "列出我的订单");
        assertThat(emptyOrd.status()).isEqualTo("SUCCEEDED");
        assertThat(emptyOrd.answer()).isEqualTo("你的店铺目前还没有订单记录。");
        assertThat(tools.posts.get()).isEqualTo(before + 1);
        assertReceipt(emptyOrd.executionId(), "list_orders", "SUCCEEDED");
        var args = json.readTree(jdbc.queryForObject(
                "SELECT tool_arguments FROM agent_tool_receipt WHERE execution_id=?", String.class, emptyOrd.executionId()));
        assertThat(args.path("page").asInt()).isEqualTo(1);
        assertThat(args.path("size").asInt()).isEqualTo(10);
        assertThat(args.hasNonNull("start_time") || args.hasNonNull("end_time")).isFalse();
    }

    @Test
    void rcOrderContracts() throws Exception {
        connectPeer();
        var owner = new Subject(merchant, user, conversation, session.token(), identity);
        var other = createActor(true);
        insertProduct(merchant, "SKU-M1-APPLE", "红富士苹果", "19.90", "ON_SALE");
        insertProduct(other.merchantId, "SKU-M2-ONLY", "商家B专属咖啡", "45.00", "ON_SALE");
        insertOrder(other.merchantId, "ORD-M2-ONLY", "PAID", "45.00", "45.00", YESTERDAY_PAID, YESTERDAY_PAID);
        var products = chat(owner, conversation, "我的店铺现在有什么商品？");
        assertThat(products.status()).isEqualTo("SUCCEEDED");
        assertThat(products.answer()).contains("SKU-M1-APPLE").doesNotContain("SKU-M2-ONLY");
        assertReceipt(products.executionId(), "list_products", "SUCCEEDED");
        assertEmptyOrders(owner);
        int before = tools.posts.get();
        var ambiguous = chat(owner, conversation, "我最近有哪些订单？");
        assertThat(ambiguous.status()).isEqualTo("FAILED");
        assertThat(ambiguous.errorCode()).isEqualTo("CAPABILITY_UNSUPPORTED");
        assertThat(tools.posts.get()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt WHERE execution_id=?",
                Integer.class, ambiguous.executionId())).isZero();
    }

    private record Subject(long merchantId, long userId, long conversationId, String token,
                           com.shoppilot.backend.common.auth.ExecutionIdentity identity) { }

    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void fullBatch02CrossComponentMatrixWithTwoMerchantsAndEmptyMerchant() throws Exception {
        connectPeer();

        // 商家 A（主合成商家）
        var merchantA = new Subject(merchant, user, conversation, session.token(), identity);
        long convA = merchantA.conversationId();
        long prodA1 = insertProduct(merchantA.merchantId(), "SKU-M1-APPLE", "红富士苹果", "19.90", "ON_SALE");
        insertProduct(merchantA.merchantId(), "SKU-M1-TEA", "龙井绿茶", "68.00", "OFF_SHELF");
        long ordA1 = insertOrder(merchantA.merchantId(), "ORD-M1-PAID", "PAID", "88.00", "88.00", YESTERDAY_PAID, YESTERDAY_PAID);
        insertOrderItem(merchantA.merchantId(), ordA1, 1, prodA1, "红富士苹果", "44.00", 2, "88.00");
        insertRefund(merchantA.merchantId(), ordA1, "REF-M1-01", "SUCCEEDED", "10.00", YESTERDAY_PAID.plusSeconds(300));
        insertOrder(merchantA.merchantId(), "ORD-M1-CREATED", "CREATED", "30.00", "0.00", TODAY_CREATED, null);

        // 商家 B（独立对比商家，用于跨租户隔离验证）
        var actorB = createActor(true);
        var merchantB = new Subject(actorB.merchantId, actorB.userId, actorB.conversationId, actorB.session.token(), actorB.identity);
        long convB = merchantB.conversationId();
        long prodB1 = insertProduct(merchantB.merchantId(), "SKU-M2-ONLY", "商家B专属咖啡", "45.00", "ON_SALE");
        long ordB1 = insertOrder(merchantB.merchantId(), "ORD-M2-ONLY", "PAID", "45.00", "45.00", YESTERDAY_PAID, YESTERDAY_PAID);
        insertOrderItem(merchantB.merchantId(), ordB1, 1, prodB1, "商家B专属咖啡", "45.00", 1, "45.00");

        // 商家 C（空目录商家，验证空商品/空订单列表属于正常 SUCCEEDED）
        var actorC = createActor(true);
        var merchantC = new Subject(actorC.merchantId, actorC.userId, actorC.conversationId, actorC.session.token(), actorC.identity);
        long convC = merchantC.conversationId();

        // 1. 商品列表（含混合问候防误拦截 + 筛选）
        var listProdRes = chat(merchantA, convA, "你好，帮我查一下名称包含苹果的在售商品");
        assertThat(listProdRes.status()).isEqualTo("SUCCEEDED");
        assertThat(listProdRes.answer()).contains("红富士苹果", "SKU-M1-APPLE", "19.90").doesNotContain("商家B专属咖啡", "龙井绿茶");
        assertReceipt(listProdRes.executionId(), "list_products", "SUCCEEDED");

        // 2. 商品详情（SKU）
        var prodDetailRes = chat(merchantA, convA, "查看 SKU-M1-APPLE 的商品详情");
        assertThat(prodDetailRes.status()).isEqualTo("SUCCEEDED");
        assertThat(prodDetailRes.answer()).contains("红富士苹果", "SKU-M1-APPLE", "19.90", "在售").doesNotContain("库存");
        assertReceipt(prodDetailRes.executionId(), "get_product_detail", "SUCCEEDED");

        // 3. 订单列表（昨天已付款 + 待处理订单）
        var listOrdPaid = chat(merchantA, convA, "昨天有哪些已付款订单？");
        assertThat(listOrdPaid.status()).isEqualTo("SUCCEEDED");
        assertThat(listOrdPaid.answer()).contains("ORD-M1-PAID", "88.00").doesNotContain("ORD-M2-ONLY", "ORD-M1-CREATED");
        assertReceipt(listOrdPaid.executionId(), "list_orders", "SUCCEEDED");

        var listOrdCreated = chat(merchantA, convA, "查看待处理订单");
        assertThat(listOrdCreated.status()).isEqualTo("SUCCEEDED");
        assertThat(listOrdCreated.answer()).contains("ORD-M1-CREATED", "待支付").doesNotContain("ORD-M1-PAID");

        // 4. 订单详情（含商品明细与退款快照）
        var ordDetailRes = chat(merchantA, convA, "查看订单 ORD-M1-PAID 详情");
        assertThat(ordDetailRes.status()).isEqualTo("SUCCEEDED");
        assertThat(ordDetailRes.answer()).contains("ORD-M1-PAID", "88.00", "红富士苹果", "REF-M1-01");
        assertReceipt(ordDetailRes.executionId(), "get_order_detail", "SUCCEEDED");

        // 5 & 6. 空商品列表 & 空订单列表（必须为 SUCCEEDED，绝非 PARAM_INVALID）
        var emptyProd = chat(merchantC, convC, "我的店铺现在有什么商品？");
        assertThat(emptyProd.status()).isEqualTo("SUCCEEDED");
        assertThat(emptyProd.answer()).isEqualTo("你的店铺目前还没有商品。");

        assertEmptyOrders(merchantC);

        // 7 & 8. 商品不存在 & 订单不存在
        var missingProd = chat(merchantA, convA, "查看 SKU-NO-SUCH 的商品详情");
        assertThat(missingProd.status()).isEqualTo("SUCCEEDED");
        assertThat(missingProd.answer()).contains("未找到对应商品");

        var missingOrd = chat(merchantA, convA, "查看订单 ORD-NO-SUCH 详情");
        assertThat(missingOrd.status()).isEqualTo("SUCCEEDED");
        assertThat(missingOrd.answer()).contains("未找到对应订单");

        // 10. 参数缺失（必须 FAILED + MISSING_BUSINESS_PARAM，不猜测 ID）
        var missingParam = chat(merchantA, convA, "这个商品多少钱？");
        assertThat(missingParam.status()).isEqualTo("FAILED");
        assertThat(missingParam.errorCode()).isEqualTo("MISSING_BUSINESS_PARAM");

        // 11 & 12. 跨商家商品查询 & 跨商家订单查询（不泄露商家 B 存在性）
        var crossProd = chat(merchantA, convA, "查看 SKU-M2-ONLY 的商品详情");
        assertThat(crossProd.status()).isEqualTo("SUCCEEDED");
        assertThat(crossProd.answer()).contains("未找到对应商品").doesNotContain("商家B专属咖啡", "45.00");

        var crossOrd = chat(merchantA, convA, "查看订单 ORD-M2-ONLY 详情");
        assertThat(crossOrd.status()).isEqualTo("SUCCEEDED");
        assertThat(crossOrd.answer()).contains("未找到对应订单").doesNotContain("45.00");

        // 商家 B 查自己的商品/订单正常可见
        var ownProdB = chat(merchantB, convB, "我的店铺现在有什么商品？");
        assertThat(ownProdB.status()).isEqualTo("SUCCEEDED");
        assertThat(ownProdB.answer()).contains("商家B专属咖啡", "SKU-M2-ONLY").doesNotContain("红富士苹果");
        var foreignDetail = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/agent-executions/" + listProdRes.executionId()))
                .header("Authorization", "Bearer " + merchantB.token()).GET().build();
        var foreignResponse = http.send(foreignDetail, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(foreignResponse.statusCode()).isEqualTo(404);
        assertThat(json.readTree(foreignResponse.body()).path("data").isNull()).isTrue();

        // 17. 原销售统计工具回归（商家 A 昨天仅 88.00 CNY / 1 笔，绝不混入商家 B）
        var salesReg = chat(merchantA, convA, "昨天卖了多少钱？");
        assertThat(salesReg.status()).isEqualTo("SUCCEEDED");
        assertThat(salesReg.answer()).contains("88.00 CNY", "支付订单 1 笔");
        assertReceipt(salesReg.executionId(), "get_sales_summary", "SUCCEEDED");

        // 18. 简单对话零模型调用回归 & 未开放库存能力零模型调用拦截
        var fastGreeting = chat(merchantA, convA, "你好？");
        assertThat(fastGreeting.status()).isEqualTo("SUCCEEDED");
        assertThat(fastGreeting.answer()).isEqualTo("你好，我是 ShopPilot AI 经营助手。");
        assertThat(fastGreeting.promptTokens()).isNull();

        var fastCap = chat(merchantA, convA, "你能做什么？");
        assertThat(fastCap.status()).isEqualTo("SUCCEEDED");
        assertThat(fastCap.answer()).contains("商品列表", "订单列表", "销售额", "知识库");
        assertThat(fastCap.promptTokens()).isNull();

        var unsupportedInv = chat(merchantA, convA, "看看库存不足的商品");
        assertThat(unsupportedInv.status()).isEqualTo("FAILED");
        assertThat(unsupportedInv.errorCode()).isEqualTo("CAPABILITY_UNSUPPORTED");

        // 9, 14, 15. 直接对真实 P02 端点验证：非法分页(size=21)、未授权调用(无效 Grant)、幂等重放与篡改参数拒绝
        verifyDirectP02SecurityAndIdempotency(merchantA, convA);

        // 16 & 20. 验证无遗留 RUNNING 执行记录
        Integer runningLeft = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_execution WHERE merchant_id IN (?, ?, ?) AND status = 'RUNNING'",
                Integer.class, merchantA.merchantId(), merchantB.merchantId(), merchantC.merchantId()
        );
        assertThat(runningLeft).isZero();
    }

    private void verifyDirectP02SecurityAndIdempotency(Subject actor, long convId) throws Exception {
        // 创建一个合法 RUNNING execution + 真实 Redis Grant 以直接验证 P02 HTTP 边界
        var started = startRawExecution(actor, convId);
        try {
            // 9. 非法分页 size=21 -> 400 PARAM_INVALID
            var badPage = postInternalTool("/internal/v1/tools/products/list", started.grant(), started.requestId(),
                    "{\"tool_call_id\":\"bad-page\",\"page\":1,\"size\":21}");
            assertThat(badPage.statusCode()).isEqualTo(400);
            assertThat(json.readTree(badPage.body()).get("code").stringValue()).isEqualTo("PARAM_INVALID");

            // 14. 未授权调用（非法 Grant）-> 403 EXECUTION_GRANT_INVALID
            var badGrant = postInternalTool("/internal/v1/tools/products/list", "x".repeat(43), started.requestId(),
                    "{\"tool_call_id\":\"bad-grant\",\"page\":1,\"size\":5}");
            assertThat(badGrant.statusCode()).isEqualTo(403);

            // 15. 重复请求幂等性（同 tool_call_id + 同参数 -> 返回同一结果且仅 1 条 V003 回执）
            String okBody = "{\"tool_call_id\":\"idem-1\",\"page\":1,\"size\":5}";
            var first = postInternalTool("/internal/v1/tools/products/list", started.grant(), started.requestId(), okBody);
            var second = postInternalTool("/internal/v1/tools/products/list", started.grant(), started.requestId(), okBody);
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(second.statusCode()).isEqualTo(200);
            assertThat(json.readTree(second.body()).get("data")).isEqualTo(json.readTree(first.body()).get("data"));
            Integer receiptCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_tool_receipt WHERE execution_id = ?", Integer.class, started.executionId());
            assertThat(receiptCount).isEqualTo(1);

            // 同 tool_call_id 篡改参数 -> 400 PARAM_INVALID
            var tampered = postInternalTool("/internal/v1/tools/products/list", started.grant(), started.requestId(),
                    "{\"tool_call_id\":\"idem-1\",\"page\":2,\"size\":5}");
            assertThat(tampered.statusCode()).isEqualTo(400);
            assertThat(json.readTree(tampered.body()).get("code").stringValue()).isEqualTo("PARAM_INVALID");
        } finally {
            // 收敛该测试执行并清理其 Grant，避免残留 RUNNING
            jdbc.update("UPDATE agent_execution SET status = 'FAILED', error_code = 'AGENT_EXECUTION_FAILED', finished_at = UTC_TIMESTAMP(3) WHERE id = ?",
                    started.executionId());
            grants.revoke(actor.merchantId(), actor.userId(), convId, started.executionId());
        }
    }

    private record RawExec(long executionId, String requestId, String grant) { }

    private RawExec startRawExecution(Subject actor, long convId) {
        String reqId = UUID.randomUUID().toString();
        var started = service.start(actor.identity(), new com.shoppilot.backend.dto.StartExecutionCommand(
                convId, reqId, "直接P02测试"));
        return new RawExec(started.execution().getId(), started.execution().getRequestId(), started.grant().raw());
    }

    private HttpResponse<String> postInternalTool(String path, String rawGrant, String requestId, String body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("X-Service-Key", internalAuth.outgoingCredential().equals(incomingKey()) ? "" : incomingKey())
                .header("X-Execution-Grant", rawGrant)
                .header("X-Request-ID", requestId)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @org.springframework.beans.factory.annotation.Value("${execution.service.incoming-key}")
    private String configuredIncomingKey;

    private String incomingKey() {
        return configuredIncomingKey;
    }

    private record ChatResult(long executionId, String status, String answer, String errorCode, String promptTokens) { }

    private ChatResult chat(Subject actor, long conversationId, String question) throws Exception {
        String clientReqId = UUID.randomUUID().toString();
        String payload = json.writeValueAsString(Map.of(
                "conversation_id", Long.toString(conversationId),
                "client_request_id", clientReqId,
                "content", question
        ));
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/chat/stream"))
                .header("Authorization", "Bearer " + actor.token())
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(resp.statusCode()).isEqualTo(200);
        long executionId = -1;
        String terminalStatus = null;
        String errorCode = null;
        String promptTokens = null;
        var deltas = new StringBuilder();
        try (var reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String event = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    JsonNode data = json.readTree(line.substring(5).trim());
                    if (executionId < 0 && data.has("execution_id")) {
                        executionId = Long.parseLong(data.get("execution_id").stringValue());
                    }
                    if ("delta".equals(event)) {
                        deltas.append(data.get("text").stringValue());
                    } else if ("error".equals(event)) {
                        errorCode = data.get("code").stringValue();
                    } else if ("done".equals(event)) {
                        terminalStatus = data.get("status").stringValue();
                        promptTokens = data.get("prompt_tokens").isNull() ? null : data.get("prompt_tokens").stringValue();
                        break;
                    }
                }
            }
        }
        assertThat(executionId).isPositive();
        // 核验 V16 持久化状态与 SSE 一致
        var detailReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/agent-executions/" + executionId))
                .header("Authorization", "Bearer " + actor.token())
                .GET().build();
        var detailResp = http.send(detailReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(detailResp.statusCode()).isEqualTo(200);
        JsonNode view = json.readTree(detailResp.body()).get("data");
        assertThat(view.get("status").stringValue()).isEqualTo(terminalStatus);
        var actualToolNames = new ArrayList<String>();
        var names = view.path("tool_names");
        assertThat(names.isArray()).isTrue();
        names.forEach(value -> actualToolNames.add(value.stringValue()));
        var expectedToolNames = jdbc.queryForList("""
                SELECT tool_name FROM agent_tool_receipt
                WHERE execution_id=? AND completed_at IS NOT NULL ORDER BY tool_seq
                """, String.class, executionId);
        assertThat(actualToolNames).containsExactlyElementsOf(expectedToolNames);
        if (errorCode != null) {
            assertThat(view.get("error_code").stringValue()).isEqualTo(errorCode);
        }
        String persistedAnswer = deltas.toString();
        if ("SUCCEEDED".equals(terminalStatus)) {
            String dbContent = jdbc.queryForObject(
                    "SELECT content FROM chat_message WHERE execution_id = ? AND role = 'ASSISTANT'",
                    String.class, executionId);
            assertThat(dbContent).isNotBlank();
            persistedAnswer = dbContent;
        }
        return new ChatResult(executionId, terminalStatus, persistedAnswer, errorCode, promptTokens);
    }

    private void assertReceipt(long executionId, String toolName, String status) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT tool_name, tool_status FROM agent_tool_receipt WHERE execution_id = ?", executionId);
        assertThat(row.get("tool_name")).isEqualTo(toolName);
        assertThat(row.get("tool_status")).isEqualTo(status);
    }

    private long insertProduct(long merchantId, String sku, String name, String price, String status) {
        var holder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO product (merchant_id, sku, name, price, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            ps.setString(2, sku);
            ps.setString(3, name);
            ps.setBigDecimal(4, new BigDecimal(price));
            ps.setString(5, status);
            return ps;
        }, holder);
        long id = holder.getKey().longValue();
        createdProducts.add(id);
        return id;
    }

    private long insertOrder(long merchantId, String orderNo, String status, String orderAmt, String paidAmt,
                             Instant orderedAt, Instant paidAt) {
        var holder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO orders (merchant_id, order_no, status, order_amount, paid_amount, ordered_at, paid_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            ps.setString(2, orderNo);
            ps.setString(3, status);
            ps.setBigDecimal(4, new BigDecimal(orderAmt));
            ps.setBigDecimal(5, new BigDecimal(paidAmt));
            ps.setTimestamp(6, Timestamp.from(orderedAt));
            if (paidAt == null) ps.setNull(7, java.sql.Types.TIMESTAMP);
            else ps.setTimestamp(7, Timestamp.from(paidAt));
            ps.setTimestamp(8, Timestamp.from(orderedAt));
            ps.setTimestamp(9, Timestamp.from(paidAt == null ? orderedAt : paidAt));
            return ps;
        }, holder);
        long id = holder.getKey().longValue();
        createdOrders.add(id);
        return id;
    }

    private void insertOrderItem(long merchantId, long orderId, int lineNo, long productId, String productName,
                                 String unitPrice, long qty, String lineAmt) {
        var holder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO order_item (merchant_id, order_id, line_no, product_id, product_name, unit_price, quantity, line_amount, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            ps.setLong(2, orderId);
            ps.setInt(3, lineNo);
            ps.setLong(4, productId);
            ps.setString(5, productName);
            ps.setBigDecimal(6, new BigDecimal(unitPrice));
            ps.setLong(7, qty);
            ps.setBigDecimal(8, new BigDecimal(lineAmt));
            return ps;
        }, holder);
        createdOrderItems.add(holder.getKey().longValue());
    }

    private void insertRefund(long merchantId, long orderId, String refundNo, String status, String amount, Instant reqAt) {
        var holder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO refund (merchant_id, order_id, refund_no, status, amount, requested_at, succeeded_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            ps.setLong(2, orderId);
            ps.setString(3, refundNo);
            ps.setString(4, status);
            ps.setBigDecimal(5, new BigDecimal(amount));
            ps.setTimestamp(6, Timestamp.from(reqAt));
            ps.setTimestamp(7, Timestamp.from(reqAt));
            return ps;
        }, holder);
        createdRefunds.add(holder.getKey().longValue());
    }

    @Override
    @AfterEach
    void cleanup() {
        // 先删除本轮产生的 V003 agent_tool_receipt（因外键 RESTRICT 约束）再清理业务与会话数据
        var merchantIds = new ArrayList<Long>();
        if (merchant > 0) merchantIds.add(merchant);
        for (var actor : ownedActors) {
            if (actor.merchantId > 0) merchantIds.add(actor.merchantId);
        }
        for (Long mid : merchantIds) {
            jdbc.update("""
                    DELETE r FROM agent_tool_receipt r
                    JOIN agent_execution e ON e.id = r.execution_id
                    WHERE e.merchant_id = ?
                    """, mid);
        }
        for (Long id : createdRefunds) jdbc.update("DELETE FROM refund WHERE id = ?", id);
        for (Long id : createdOrderItems) jdbc.update("DELETE FROM order_item WHERE id = ?", id);
        for (Long id : createdOrders) jdbc.update("DELETE FROM orders WHERE id = ?", id);
        for (Long id : createdProducts) jdbc.update("DELETE FROM product WHERE id = ?", id);
        createdRefunds.clear();
        createdOrderItems.clear();
        createdOrders.clear();
        createdProducts.clear();
        super.cleanup();
    }

    @AfterAll
    static void stopPeer() throws Exception {
        if (input != null) input.close();
        if (peer != null) {
            peer.destroy();
            if (!peer.waitFor(5, TimeUnit.SECONDS)) peer.destroyForcibly();
        }
    }
}
