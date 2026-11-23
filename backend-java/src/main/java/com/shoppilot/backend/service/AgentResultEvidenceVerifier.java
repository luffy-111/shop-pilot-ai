package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** B3-3 只读候选验证。后续 Finish 必须在自己的事务中重新核验事实。 */
@Service
public final class AgentResultEvidenceVerifier {
    public static final String SAFE_GREETING = "你好，我是 ShopPilot AI 经营助手。";

    public record VerifiedCandidate(AgentFinishService.ExecutionScope scope, String answer,
                                    List<AgentEvent.ModelUsage> providerReports, List<SalesFact> facts) {
        public VerifiedCandidate {
            providerReports = List.copyOf(providerReports);
            facts = List.copyOf(facts);
        }
        @Override public String toString() { return "VerifiedCandidate[scope=" + scope + "]"; }
    }

    public record SalesFact(Long receiptId, AgentEvent.ToolReference reference, String amount, String paidOrderCount,
                            boolean hasData) {
        public String currency() { return "CNY"; }
        public String basis() { return "PAID_AT_GROSS"; }
    }

    public static final class EvidenceRejected extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        public EvidenceRejected() { super("Internal tool evidence could not be verified"); }
    }

    private final AgentToolReceiptMapper receipts;
    private final PlatformTransactionManager transactions;
    private final Clock clock;
    private final JsonMapper json;

    public AgentResultEvidenceVerifier(AgentToolReceiptMapper receipts, PlatformTransactionManager transactions,
                                       Clock clock, JsonMapper json) {
        this.receipts = receipts;
        this.transactions = transactions;
        this.clock = clock;
        this.json = json;
    }

    public Optional<VerifiedCandidate> verify(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope,
            Instant deadline, ResultCollector.RealInput input, BooleanSupplier stopped) {
        var done = input.done();
        var header = done.header();
        require(Objects.equals(scope.requestId(), header.requestId())
                && scope.executionId().toString().equals(header.executionId())
                && scope.conversationId().toString().equals(header.conversationId())
                && done.executionResult() instanceof AgentEvent.RealExecutionResult);
        var reported = (AgentEvent.RealExecutionResult) done.executionResult();
        try {
            var transaction = new TransactionTemplate(transactions);
            transaction.setReadOnly(true);
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            long initial = remainingMillis(deadline, stopped);
            // JDBC 秒级超时向下取整，剩余不足一秒时拒绝启动核验。
            require(initial >= 1000);
            transaction.setTimeout((int) (initial / 1000));
            var rows = transaction.execute(ignored -> receipts.readEvidence(identity.merchantId(), identity.userId(),
                    scope.conversationId(), scope.executionId(), scope.requestId(), deadline, remainingMillis(deadline, stopped)));
            remainingMillis(deadline, stopped);
            var verified = reconcile(scope, done.status(), reported, rows, input.quarantinedText());
            remainingMillis(deadline, stopped);
            return verified;
        } catch (RuntimeException failure) {
            throw new EvidenceRejected();
        }
    }

    private Optional<VerifiedCandidate> reconcile(AgentFinishService.ExecutionScope scope, String status,
            AgentEvent.RealExecutionResult reported, List<AgentToolReceiptMapper.EvidenceRow> rows, String quarantined) {
        boolean success = "SUCCEEDED".equals(status);
        var references = reported.toolCalls();
        require(rows != null && !rows.isEmpty() && rows.size() <= 5
                && rows.stream().allMatch(row -> scope.executionId().equals(row.executionId())));
        boolean noReceipts = rows.size() == 1 && rows.get(0).receiptId() == null;
        require(references.size() == (noReceipts ? 0 : rows.size()));
        var facts = new ArrayList<SalesFact>();
        for (int i = 0; i < references.size(); i++) {
            var ref = references.get(i);
            var row = rows.get(i);
            require(row.receiptId() != null && Objects.equals(row.toolSeq(), ref.toolSeq())
                    && Arrays.equals(row.callId(), ref.toolCallId().getBytes(StandardCharsets.UTF_8))
                    && ref.toolName().equals(row.toolName())
                    && arguments(ref.arguments()).equals(json.readTree(row.arguments())));
            if ("SUCCEEDED".equals(row.status())) facts.add(salesFact(ref, row));
            else require(!success && "FAILED".equals(row.status()));
        }
        if (!success) return Optional.empty();
        String answer;
        if (facts.isEmpty()) {
            require(SAFE_GREETING.equals(quarantined));
            answer = SAFE_GREETING;
        } else {
            answer = render(facts.get(facts.size() - 1));
        }
        return Optional.of(new VerifiedCandidate(scope, answer, reported.modelUsage(), facts));
    }

    private ObjectNode arguments(AgentEvent.SalesArguments args) {
        return json.createObjectNode().put("start_time", args.startTime()).put("end_time", args.endTime())
                .put("time_zone", args.timeZone());
    }

    private SalesFact salesFact(AgentEvent.ToolReference ref, AgentToolReceiptMapper.EvidenceRow row) {
        var projected = json.readTree(row.salesFact());
        var expectedInterval = arguments(ref.arguments()).put("boundary", "[start,end)");
        require(expectedInterval.equals(projected.get("interval"))
                && "CNY".equals(text(projected, "currency")) && "PAID_AT_GROSS".equals(text(projected, "basis")));
        String amount = text(projected, "sales_amount");
        String count = text(projected, "paid_order_count");
        var hasData = projected.get("has_data");
        require(amount.matches("(0|[1-9][0-9]*)\\.[0-9]{2}") && count.matches("0|[1-9][0-9]*")
                && hasData != null && hasData.isBoolean() && (hasData.booleanValue() != "0".equals(count)));
        return new SalesFact(row.receiptId(), ref, amount, count, hasData.booleanValue());
    }

    private static String render(SalesFact fact) {
        var args = fact.reference().arguments();
        String answer = "统计区间 [%s, %s)（%s）：销售额 %s %s，支付订单 %s 笔，统计口径 %s。"
                .formatted(args.startTime(), args.endTime(), args.timeZone(), fact.amount(), fact.currency(),
                        fact.paidOrderCount(), fact.basis());
        return fact.hasData() ? answer : answer + "该区间没有支付订单。";
    }

    private static String text(JsonNode node, String field) {
        var value = node.get(field);
        require(value != null && value.isString() && value.stringValue().length() <= 64);
        return value.stringValue();
    }

    private long remainingMillis(Instant deadline, BooleanSupplier stopped) {
        long millis = Duration.between(clock.instant(), deadline).toMillis();
        require(!stopped.getAsBoolean() && millis > 0);
        return Math.min(millis, 5000);
    }

    private static void require(boolean condition) {
        if (!condition) throw new EvidenceRejected();
    }
}
