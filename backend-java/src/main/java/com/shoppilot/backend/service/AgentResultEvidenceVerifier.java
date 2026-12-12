package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.SemanticModelHistory;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.vo.SourceView;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** 完整流的只读初核，以及 Finish 在已有写事务中的事实复核。 */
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

    private record BusinessToolFact(Long receiptId, AgentEvent.ToolReference reference, JsonNode arguments, JsonNode result) { }

    private record MatchedReceipts(List<SalesFact> salesFacts, List<BusinessToolFact> businessFacts) {
        boolean isEmpty() { return salesFacts.isEmpty() && businessFacts.isEmpty(); }
    }

    public enum EvidenceRule { EVIDENCE_MISMATCH, EVIDENCE_CHECK_FAILED, NO_TOOL_GREETING }

    public static final class EvidenceRejected extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final EvidenceRule rule;
        public EvidenceRejected() { this(EvidenceRule.EVIDENCE_MISMATCH); }
        private EvidenceRejected(EvidenceRule rule) {
            super("Internal tool evidence could not be verified");
            this.rule = rule;
        }
        public EvidenceRule rule() { return rule; }
    }

    private final AgentToolReceiptMapper receipts;
    private final PlatformTransactionManager transactions;
    private final Clock clock;
    private final JsonMapper json;
    private KnowledgeFinishEvidence knowledge;
    private ChatMessageMapper messages;

    public AgentResultEvidenceVerifier(AgentToolReceiptMapper receipts, PlatformTransactionManager transactions,
                                       Clock clock, JsonMapper json) {
        this.receipts = receipts;
        this.transactions = transactions;
        this.clock = clock;
        this.json = json;
    }

    @Autowired(required = false)
    void configureKnowledge(KnowledgeFinishEvidence knowledge) { this.knowledge = knowledge; }

    @Autowired(required = false)
    void configureMessages(ChatMessageMapper messages) { this.messages = messages; }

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
            var verified = reconcile(identity, scope, done.status(), reported, rows, input.quarantinedText());
            remainingMillis(deadline, stopped);
            return verified;
        } catch (EvidenceRejected rejected) {
            throw rejected;
        } catch (RuntimeException failure) {
            throw new EvidenceRejected(EvidenceRule.EVIDENCE_CHECK_FAILED);
        }
    }

    private Optional<VerifiedCandidate> reconcile(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope, String status,
            AgentEvent.RealExecutionResult reported, List<AgentToolReceiptMapper.EvidenceRow> rows, String quarantined) {
        boolean success = "SUCCEEDED".equals(status);
        var matched = matchReceipts(scope, status, reported, rows);
        var facts = matched.salesFacts();
        if (reported.fastPath() != null) {
            var kind = SimpleDialogFastPath.Kind.fromWire(reported.fastPath());
            require(success && kind != null && matched.isEmpty() && reported.knowledge() == null
                    && reported.modelUsage().isEmpty() && reported.toolCalls().isEmpty());
            if (!kind.reply().equals(quarantined)) {
                throw new EvidenceRejected(EvidenceRule.NO_TOOL_GREETING);
            }
            verifyFastPathUserQuestion(identity, scope, kind);
            return Optional.of(new VerifiedCandidate(scope, kind.reply(), reported.modelUsage(), facts));
        }
        if (reported.knowledge() != null) {
            require(knowledge != null && matched.isEmpty() && quarantined.isEmpty()
                    && (!success || knowledge.validProof(identity, scope, reported.knowledge())));
            return success ? Optional.of(new VerifiedCandidate(scope, KnowledgeFinishEvidence.render(reported.knowledge()),
                    reported.modelUsage(), facts)) : Optional.empty();
        }
        if (!success) return Optional.empty();
        if (matched.isEmpty() && !SAFE_GREETING.equals(quarantined)) {
            throw new EvidenceRejected(EvidenceRule.NO_TOOL_GREETING);
        }
        return Optional.of(new VerifiedCandidate(scope, renderAnswer(matched), reported.modelUsage(), facts));
    }

    private MatchedReceipts matchReceipts(AgentFinishService.ExecutionScope scope, String status,
            AgentEvent.RealExecutionResult reported, List<AgentToolReceiptMapper.EvidenceRow> rows) {
        boolean success = "SUCCEEDED".equals(status);
        var references = reported.toolCalls();
        require(rows != null && !rows.isEmpty() && rows.size() <= 5
                && rows.stream().allMatch(row -> scope.executionId().equals(row.executionId())));
        boolean noReceipts = rows.size() == 1 && rows.get(0).receiptId() == null;
        require(references.size() == (noReceipts ? 0 : rows.size()));
        var salesFacts = new ArrayList<SalesFact>();
        var businessFacts = new ArrayList<BusinessToolFact>();
        for (int i = 0; i < references.size(); i++) {
            var ref = references.get(i);
            var row = rows.get(i);
            var expectedArgs = toolArgumentsNode(ref);
            require(row.receiptId() != null && Objects.equals(row.toolSeq(), ref.toolSeq())
                    && Arrays.equals(row.callId(), ref.toolCallId().getBytes(StandardCharsets.UTF_8))
                    && ref.toolName().equals(row.toolName())
                    && expectedArgs.equals(json.readTree(row.arguments())));
            if ("SUCCEEDED".equals(row.status())) {
                if ("get_sales_summary".equals(ref.toolName())) {
                    salesFacts.add(salesFact(ref, row.receiptId(), json.readTree(row.salesFact())));
                } else {
                    var resultNode = json.readTree(row.salesFact());
                    require(resultNode != null && resultNode.isObject());
                    try {
                        FinishExecutionCommand.validateCatalogToolReceipt(ref.toolName(), expectedArgs, resultNode);
                    } catch (IllegalArgumentException invalid) {
                        throw new EvidenceRejected();
                    }
                    businessFacts.add(new BusinessToolFact(row.receiptId(), ref, expectedArgs, resultNode));
                }
            } else {
                require(!success && "FAILED".equals(row.status()));
            }
        }
        return new MatchedReceipts(salesFacts, businessFacts);
    }

    AgentExecutionService.PreparedFinish prepareFinish(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope,
                                                        Instant deadline, AgentEvent.Done done) {
        return prepareFinish(identity, scope, deadline, done, false);
    }

    AgentExecutionService.PreparedFinish prepareFinish(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope,
                                                        Instant deadline, AgentEvent.Done done, boolean grossOnly) {
        return prepareFinish(identity, scope, deadline, done,
                grossOnly ? com.shoppilot.backend.context.SalesTurnPlan.GROSS : null);
    }

    AgentExecutionService.PreparedFinish prepareFinish(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope,
                                                        Instant deadline, AgentEvent.Done done, String approvedMetric) {
        var reported = (AgentEvent.RealExecutionResult) done.executionResult();
        try {
            validateModelLinks(done.status(), reported);
            // 会话和执行已持锁，P02 认领与完成回执也必须先取得同一对锁。
            var rows = receipts.readEvidence(identity.merchantId(), identity.userId(), scope.conversationId(),
                    scope.executionId(), scope.requestId(), deadline, finishBudget(deadline));
            var matched = matchReceipts(scope, done.status(), reported, rows);
            var facts = matched.salesFacts();
            var tools = json.createArrayNode();
            for (int i = 0; i < reported.toolCalls().size(); i++) {
                var ref = reported.toolCalls().get(i);
                var observed = rows.get(i);
                finishBudget(deadline);
                var receipt = receipts.lockCall(scope.executionId(), ref.toolCallId().getBytes(StandardCharsets.UTF_8));
                require(receipt != null && observed.receiptId().equals(receipt.id()) && observed.status().equals(receipt.status())
                        && observed.toolSeq().equals(receipt.sequence()) && observed.toolName().equals(receipt.name())
                        && json.readTree(observed.arguments()).equals(json.readTree(receipt.arguments())));
                var result = receipt.result() == null ? json.nullNode() : json.readTree(receipt.result());
                if ("get_sales_summary".equals(receipt.name())) {
                    if ("SUCCEEDED".equals(receipt.status())) {
                        require(salesFact(ref, receipt.id(), result).equals(
                                salesFact(ref, observed.receiptId(), json.readTree(observed.salesFact()))));
                    }
                    var interval = ref.arguments();
                    com.shoppilot.backend.context.SnapshotEvidence.appendTool(tools, ref.toolCallId(), receipt.name(),
                            receipt.status(), receipt.errorCode(), receipt.durationMs(), interval.startTime(), interval.endTime(),
                            interval.timeZone(), result);
                } else {
                    if ("SUCCEEDED".equals(receipt.status())) {
                        require(result.equals(json.readTree(observed.salesFact())));
                    }
                    var record = tools.addObject()
                            .put("call_id", ref.toolCallId())
                            .put("tool_name", receipt.name())
                            .put("status", receipt.status());
                    if (receipt.errorCode() == null) record.putNull("error_code");
                    else record.put("error_code", receipt.errorCode());
                    if (receipt.durationMs() == null) record.putNull("duration_ms");
                    else record.put("duration_ms", receipt.durationMs().toString());
                    record.set("arguments", json.readTree(receipt.arguments()));
                    record.set("result", result);
                }
            }
            boolean success = "SUCCEEDED".equals(done.status());
            if (approvedMetric != null) require(success && facts.size() == 1 && matched.businessFacts().isEmpty()
                    && reported.knowledge() == null && reported.fastPath() == null);
            SimpleDialogFastPath.Kind fastKind = null;
            if (reported.fastPath() != null) {
                fastKind = SimpleDialogFastPath.Kind.fromWire(reported.fastPath());
                require(success && fastKind != null && matched.isEmpty() && reported.knowledge() == null
                        && reported.modelUsage().isEmpty() && reported.toolCalls().isEmpty());
                verifyFastPathUserQuestion(identity, scope, fastKind);
            }
            String content = !success ? null : fastKind != null ? fastKind.reply()
                    : approvedMetric == null ? renderAnswer(matched) : switch (approvedMetric) {
                case com.shoppilot.backend.context.SalesTurnPlan.GROSS -> grossAmount(facts.get(0));
                case com.shoppilot.backend.context.SalesTurnPlan.COUNT -> paidCount(facts.get(0));
                default -> throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
            };
            List<SourceView> views = null;
            var knowledgeReport = reported.knowledge();
            if (knowledgeReport != null) {
                require(knowledge != null && matched.isEmpty() && reported.toolCalls().isEmpty());
                if (success) {
                    views = knowledge.verify(identity, scope, knowledgeReport);
                    content = KnowledgeFinishEvidence.render(knowledgeReport);
                }
            }
            String safeErr = reported.errorCode() == null ? null
                    : SimpleDialogFastPath.safeErrorMessage(reported.errorCode(), reported.errorMessage());
            var command = new FinishExecutionCommand(scope.conversationId(), scope.executionId(), done.status(), content,
                    content == null ? null : "COMPLETE", views == null ? null : json.writeValueAsString(views), reported.modelProvider(), reported.modelName(),
                    null, tools.toString(), null, reported.errorCode() == null ? null : reported.errorCode().name(),
                    safeErr);
            var checked = command.validate(json, clock);
            if (views != null) {
                var record = tools.addObject().put("call_id", knowledgeReport.toolCallId()).put("tool_name", "search_store_knowledge")
                        .put("status", "SUCCEEDED").putNull("error_code").putNull("duration_ms");
                record.putObject("arguments").put("query", knowledgeReport.query()).put("top_k", 3);
                var summary = record.putObject("result").put("hit_count", views.size());
                summary.set("sources", json.valueToTree(views));
            }
            var usage = json.createArrayNode();
            for (var call : reported.modelUsage()) {
                usage.addObject().put("call_id", call.modelCallId()).put("provider", call.provider()).put("model", call.model())
                        .put("prompt_tokens", decimal(call.promptTokens())).put("completion_tokens", decimal(call.completionTokens()));
            }
            finishBudget(deadline);
            return new AgentExecutionService.PreparedFinish(command, new FinishExecutionCommand.Validated(
                    checked.content(), checked.messageStatus(), checked.sourcesJson(), checked.sources(),
                    number(reported.promptTokens()), number(reported.completionTokens()), usage.toString(),
                    views == null ? checked.toolCalls() : tools.toString(), checked.resolvedContext(), checked.safeError()));
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
            throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        }
    }

    private void verifyFastPathUserQuestion(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope,
                                            SimpleDialogFastPath.Kind expected) {
        if (messages == null) return;
        var user = messages.findRole(identity.merchantId(), scope.conversationId(), scope.executionId(), "USER");
        require(user != null && SimpleDialogFastPath.match(user.content()) == expected);
    }

    private static void validateModelLinks(String status, AgentEvent.RealExecutionResult reported) {
        if (reported.fastPath() != null) {
            require("SUCCEEDED".equals(status)
                    && SimpleDialogFastPath.Kind.fromWire(reported.fastPath()) != null
                    && reported.knowledge() == null
                    && reported.modelUsage().isEmpty()
                    && reported.toolCalls().isEmpty()
                    && reported.modelProvider() == null
                    && reported.modelName() == null);
            return;
        }
        if (reported.knowledge() != null) {
            com.shoppilot.backend.agent.sse.RealExecutionResultReader.validateKnowledge(status, reported.modelUsage(),
                    reported.toolCalls(), reported.knowledge(), reported.semantic());
            return;
        }
        if (reported.semantic()) {
            SemanticModelHistory.validate(status, reported.modelUsage(), reported.toolCalls());
        }
        var models = new HashMap<String, AgentEvent.ModelUsage>();
        for (var call : reported.modelUsage()) {
            require((call.stage() != null) == reported.semantic()
                    && models.putIfAbsent(call.modelCallId(), call) == null);
        }
        var ids = new HashSet<String>();
        var perModel = new HashMap<String, Integer>();
        int sequence = 0;
        int lastModel = 0;
        for (var ref : reported.toolCalls()) {
            var model = models.get(ref.modelCallId());
            require(ref.toolSeq() == ++sequence && ids.add(ref.toolCallId()) && model != null
                    && (!reported.semantic() || model.stage() == AgentEvent.ModelStage.AGENT)
                    && "SUCCEEDED".equals(model.outcome()) && "tool_calls".equals(model.finishReason())
                    && model.callSeq() >= lastModel && model.proposedToolCount() != null
                    && perModel.merge(ref.modelCallId(), 1, Integer::sum) <= model.proposedToolCount());
            lastModel = model.callSeq();
        }
        if ("SUCCEEDED".equals(status)) {
            for (var call : models.values()) require(Objects.equals(call.proposedToolCount(),
                    perModel.getOrDefault(call.modelCallId(), 0)));
        }
    }

    private long finishBudget(Instant deadline) {
        long millis = Duration.between(clock.instant(), deadline).toMillis();
        if (millis <= 0) throw new BusinessException(ErrorCode.AGENT_TIMEOUT);
        return Math.min(millis, 5000);
    }

    private static String decimal(Long value) { return value == null ? null : value.toString(); }
    private static Long number(String value) { return value == null ? null : Long.valueOf(value); }

    private static String renderAnswer(MatchedReceipts matched) {
        if (!matched.businessFacts().isEmpty()) {
            var last = matched.businessFacts().get(matched.businessFacts().size() - 1);
            return BusinessToolAnswerRenderer.render(last.reference().toolName(), last.arguments(), last.result());
        }
        return answer(matched.salesFacts());
    }

    private JsonNode toolArgumentsNode(AgentEvent.ToolReference ref) {
        if ("get_sales_summary".equals(ref.toolName())) {
            require(ref.arguments() != null);
            return arguments(ref.arguments());
        }
        require(ref.rawArgumentsJson() != null);
        return json.readTree(ref.rawArgumentsJson());
    }

    private static String answer(List<SalesFact> facts) {
        return facts.isEmpty() ? SAFE_GREETING : render(facts.get(facts.size() - 1));
    }

    private static String grossAmount(SalesFact fact) {
        var args = fact.reference().arguments();
        return "统计区间 [%s, %s)（%s）销售额为 %s %s（%s）。".formatted(args.startTime(), args.endTime(),
                args.timeZone(), fact.amount(), fact.currency(), fact.basis());
    }

    private static String paidCount(SalesFact fact) {
        var args = fact.reference().arguments();
        return "统计区间 [%s, %s)（%s）支付订单数为 %s 笔（%s）。".formatted(args.startTime(), args.endTime(),
                args.timeZone(), fact.paidOrderCount(), fact.basis());
    }

    private ObjectNode arguments(AgentEvent.SalesArguments args) {
        return json.createObjectNode().put("start_time", args.startTime()).put("end_time", args.endTime())
                .put("time_zone", args.timeZone());
    }

    private SalesFact salesFact(AgentEvent.ToolReference ref, Long receiptId, JsonNode projected) {
        var expectedInterval = arguments(ref.arguments()).put("boundary", "[start,end)");
        require(expectedInterval.equals(projected.get("interval"))
                && "CNY".equals(text(projected, "currency")) && "PAID_AT_GROSS".equals(text(projected, "basis")));
        String amount = text(projected, "sales_amount");
        String count = text(projected, "paid_order_count");
        var hasData = projected.get("has_data");
        require(amount.matches("(0|[1-9][0-9]*)\\.[0-9]{2}") && count.matches("0|[1-9][0-9]*")
                && hasData != null && hasData.isBoolean() && (hasData.booleanValue() != "0".equals(count)));
        return new SalesFact(receiptId, ref, amount, count, hasData.booleanValue());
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
