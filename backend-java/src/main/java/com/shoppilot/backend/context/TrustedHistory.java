package com.shoppilot.backend.context;

import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.TurnContextMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.mapper.TurnContextMapper.Snapshot;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
public final class TrustedHistory {
    static final String POLICY = "paid-at-gross-v1";
    private static final int MAX_PRECEDING_TURNS = 4;
    private static final Set<String> METRICS = Set.of("GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT");
    private final boolean enabled;
    private final AgentExecutionMapper executions;
    private final ChatMessageMapper messages;
    private final TurnContextMapper turns;
    private final AgentToolReceiptMapper receipts;
    private final JsonMapper json;

    public TrustedHistory(@Value("${execution.agent.context.history-enabled:false}") boolean enabled,
                          AgentExecutionMapper executions, ChatMessageMapper messages, TurnContextMapper turns,
                          AgentToolReceiptMapper receipts, JsonMapper json) {
        this.enabled = enabled;
        this.executions = executions;
        this.messages = messages;
        this.turns = turns;
        this.receipts = receipts;
        this.json = json;
    }

    boolean enabled() { return enabled; }

    record Source(Snapshot snapshot, JsonNode approved) {
        Map<String, Object> reference() {
            return Map.of("execution_id", Long.toString(snapshot.executionId()), "user_message_id",
                    Long.toString(snapshot.sourceUserMessageId()), "user_seq", Long.toString(snapshot.sourceUserSeq()),
                    "topic_root_execution_id", Long.toString(snapshot.topicRootExecutionId()), "schema_version", 1,
                    "policy_version", POLICY, "digest", SnapshotEvidence.hex(snapshot.evidenceDigest()));
        }
    }

    /** 逐轮检查连续性；除经过确定性复核的纯寒暄外，任何失败直接终止扫描。 */
    Source select(Scope scope, long currentExecution, long userSeq, Instant anchor) {
        for (int scanned = 0; scanned < MAX_PRECEDING_TURNS && userSeq > 2; scanned++, userSeq -= 2) {
            var pair = messages.precedingTurn(scope.merchantId(), scope.userId(), scope.conversationId(), userSeq);
            if (pair.size() != 2) return null;
            var assistant = pair.get(0);
            var user = pair.get(1);
            Long id = user.executionId();
            if (id == null || id == currentExecution || !message(scope, id, user, "USER", userSeq - 2)
                    || !message(scope, id, assistant, "ASSISTANT", userSeq - 1)) return null;
            var execution = executions.findOwned(scope.merchantId(), scope.userId(), scope.conversationId(), id);
            var binding = turns.readBinding(scope, id);
            var topic = turns.readTopic(scope, id);
            if (!committed(scope, execution, id, anchor) || binding == null || binding.executionId() != id
                    || binding.userMessageId() != user.id() || binding.userSeq() != user.seqNo() || topic == null) return null;
            if ("BUSINESS_HEAD".equals(topic.effect())) {
                return qualify(scope, execution, binding, topic, user, assistant, true);
            }
            if (!transparent(execution, binding, topic, user, assistant)) return null;
        }
        return null;
    }

    Source completed(Scope scope, AgentExecution execution, ChatMessage user, ChatMessage assistant, Instant readAt) {
        if (execution == null || !committed(scope, execution, execution.getId(), readAt)
                || user == null || user.seqNo() == null
                || !message(scope, execution.getId(), user, "USER", user.seqNo())
                || !message(scope, execution.getId(), assistant, "ASSISTANT", user.seqNo() + 1)) return null;
        var binding = turns.readBinding(scope, execution.getId());
        var topic = turns.readTopic(scope, execution.getId());
        return binding == null || topic == null || !"BUSINESS_HEAD".equals(topic.effect()) ? null
                : qualify(scope, execution, binding, topic, user, assistant, true);
    }

    private Source qualify(Scope scope, AgentExecution execution, TurnContextMapper.BindingRow binding,
                           TurnContextMapper.TopicResult topic, ChatMessage user, ChatMessage assistant, boolean checkParent) {
        var snapshot = turns.readSnapshot(scope, execution.getId());
        if (snapshot == null || snapshot.executionId() != execution.getId() || binding.executionId() != execution.getId()
                || binding.userMessageId() != user.id() || binding.userSeq() != user.seqNo()
                || snapshot.sourceUserMessageId() != user.id() || snapshot.sourceAssistantMessageId() != assistant.id()
                || snapshot.sourceUserSeq() != user.seqNo() || snapshot.contextSchemaVersion() != 1
                || !TurnRequest.PROFILE.equals(snapshot.semanticContractVersion()) || !POLICY.equals(snapshot.policyVersion())
                || !"ANSWER".equals(topic.resultKind()) || !"ANSWER".equals(binding.resultKind())
                || !Objects.equals(topic.rootExecutionId(), snapshot.topicRootExecutionId())
                || !Objects.equals(topic.sourceExecutionId(), snapshot.inheritedFromExecutionId())
                || !Objects.equals(snapshot.clarificationId(), binding.clarificationId())
                || !"SALES_SUMMARY".equals(binding.dispatchCapability()) || binding.dispatchAttemptId() == null
                || binding.dispatchDigest() == null || binding.dispatchAuthorizedAt() == null
                || binding.turnTimeAnchor() == null || !binding.turnTimeAnchor().equals(execution.getStartedAt())
                || binding.dispatchAuthorizedAt().isBefore(binding.turnTimeAnchor())
                || binding.dispatchAuthorizedAt().isAfter(execution.getFinishedAt())
                || snapshot.createdAt() == null || snapshot.createdAt().isBefore(binding.turnTimeAnchor())
                || snapshot.createdAt().isAfter(execution.getFinishedAt()) || assistant.sourcesJson() != null
                || !equal(snapshot.sourceUserDigest(), SnapshotEvidence.sha(user.content()))
                || !equal(snapshot.sourceAssistantDigest(), SnapshotEvidence.sha(assistant.content()))) return null;
        try {
            var approved = json.readTree(snapshot.approvedContext());
            var interval = approved.get("interval");
            if (!fields(approved, "intent", "metrics", "basis", "interval", "constraints")
                    || !"BUSINESS_ANALYTICS".equals(approved.path("intent").asString())
                    || !"PAID_AT_GROSS".equals(approved.path("basis").asString())
                    || !approved.path("constraints").isArray() || !approved.path("constraints").isEmpty()
                    || !approved.path("metrics").isArray() || approved.path("metrics").size() != 1
                    || !METRICS.contains(approved.path("metrics").get(0).asString())
                    || !fields(interval, "start_time", "end_time", "time_zone")
                    || !"Asia/Shanghai".equals(interval.path("time_zone").asString())) return null;
            SalesTurnPlan.interval(interval, binding.turnTimeAnchor());
            String tool = reconstructTool(execution, interval);
            if (tool == null || !validRoot(scope, snapshot, binding, topic, approved, checkParent)) return null;
            byte[] expected = snapshot.clarificationId() == null
                    ? SnapshotEvidence.turn(json, execution.getId(), snapshot.topicRootExecutionId(), snapshot.inheritedFromExecutionId(),
                    user.id(), assistant.id(), user.seqNo(), snapshot.approvedContext(), binding.dispatchDigest(),
                    tool, snapshot.sourceUserDigest(), snapshot.sourceAssistantDigest())
                    : SnapshotEvidence.legacy(execution.getId(), snapshot.clarificationId(), binding.claimVersion(),
                    SnapshotEvidence.canonical(json, snapshot.approvedContext()), binding.dispatchDigest(), tool,
                    snapshot.sourceUserDigest(), snapshot.sourceAssistantDigest());
            return equal(snapshot.evidenceDigest(), expected) ? new Source(snapshot, approved) : null;
        } catch (IllegalArgumentException | JacksonException | BusinessException invalid) {
            return null;
        }
    }

    private boolean validRoot(Scope scope, Snapshot snapshot, TurnContextMapper.BindingRow binding,
                              TurnContextMapper.TopicResult topic, JsonNode approved, boolean checkParent) {
        var root = executions.findOwned(scope.merchantId(), scope.userId(), scope.conversationId(), snapshot.topicRootExecutionId());
        if (root == null || !owned(scope, root, snapshot.topicRootExecutionId()) || !"CHAT_API".equals(root.getExecutionSource())) {
            return false;
        }
        if (snapshot.clarificationId() != null) {
            var goal = turns.readClarification(scope, snapshot.clarificationId());
            if (!("ANSWER".equals(binding.action()) && "CONTINUE".equals(topic.relation())
                    && snapshot.inheritedFromExecutionId() == null && binding.claimVersion() != null
                    && goal != null && "CONSUMED".equals(goal.status()) && goal.originExecutionId() == snapshot.topicRootExecutionId()
                    && goal.version() - 1 == binding.claimVersion() && "CLARIFY_REQUIRED".equals(root.getStatus())
                    && "GROSS_SALES_AMOUNT".equals(approved.path("metrics").get(0).asString()))) return false;
            var claim = turns.readTransition(scope, goal.id(), binding.claimVersion());
            var consumed = turns.readTransition(scope, goal.id(), goal.version());
            var original = messages.findRole(scope.merchantId(), scope.conversationId(), root.getId(), "USER");
            return claim != null && consumed != null && original != null && original.seqNo() != null
                    && message(scope, root.getId(), original, "USER", original.seqNo()) && original.id() == goal.originUserMessageId()
                    && original.seqNo() < snapshot.sourceUserSeq()
                    && "OPEN".equals(claim.fromStatus()) && "CLAIMED".equals(claim.toStatus())
                    && Objects.equals(claim.executionId(), snapshot.executionId()) && Objects.equals(claim.messageId(), snapshot.sourceUserMessageId())
                    && "CLAIMED".equals(consumed.fromStatus()) && "CONSUMED".equals(consumed.toStatus())
                    && consumed.fromVersion() == binding.claimVersion() && Objects.equals(consumed.executionId(), snapshot.executionId())
                    && Objects.equals(consumed.messageId(), snapshot.sourceAssistantMessageId());
        }
        if (!"TURN".equals(binding.action()) || (!"SUCCEEDED".equals(root.getStatus())
                && !"CLARIFY_REQUIRED".equals(root.getStatus()))) return false;
        Long source = snapshot.inheritedFromExecutionId();
        if (source == null) return snapshot.topicRootExecutionId() == snapshot.executionId() && "INDEPENDENT".equals(topic.relation());
        if (!"CONTINUE".equals(topic.relation()) || source == snapshot.executionId()) return false;
        var parent = turns.readSnapshot(scope, source);
        if (parent == null || parent.executionId() != source || parent.topicRootExecutionId() != snapshot.topicRootExecutionId()
                || parent.sourceUserSeq() >= snapshot.sourceUserSeq()) return false;
        if (!checkParent) return true;
        // 复核直接来源的正文和证据。只沿直接边读一次，避免历史链长度扩大本轮查询。
        var sourceExecution = executions.findOwned(scope.merchantId(), scope.userId(), scope.conversationId(), source);
        if (!committed(scope, sourceExecution, source, binding.turnTimeAnchor())) return false;
        var sourceTopic = turns.readTopic(scope, source);
        var sourceBinding = turns.readBinding(scope, source);
        var user = messages.findRole(scope.merchantId(), scope.conversationId(), source, "USER");
        var assistant = messages.findRole(scope.merchantId(), scope.conversationId(), source, "ASSISTANT");
        return sourceTopic != null && "BUSINESS_HEAD".equals(sourceTopic.effect()) && sourceBinding != null
                && message(scope, source, user, "USER", parent.sourceUserSeq())
                && message(scope, source, assistant, "ASSISTANT", parent.sourceUserSeq() + 1)
                && qualify(scope, sourceExecution, sourceBinding, sourceTopic, user, assistant, false) != null;
    }

    private String reconstructTool(AgentExecution execution, JsonNode interval) {
        var tool = SnapshotEvidence.readExact(json, execution.getToolCalls());
        if (!tool.isArray() || tool.size() != 1) return null;
        var entry = tool.get(0);
        if (!fields(entry, "call_id", "tool_name", "status", "error_code", "duration_ms", "arguments", "result")
                || !entry.path("call_id").isString() || !interval.equals(entry.path("arguments"))
                || receipts.lastSequence(execution.getId()) != 1) return null;
        String callId = entry.path("call_id").asString();
        if (callId.isEmpty()) return null;
        var receipt = receipts.readCall(execution.getId(), callId.getBytes(StandardCharsets.UTF_8));
        if (receipt == null || !Integer.valueOf(1).equals(receipt.sequence()) || !"get_sales_summary".equals(receipt.name())
                || !"SUCCEEDED".equals(receipt.status()) || receipt.errorCode() != null || receipt.result() == null
                || !interval.equals(json.readTree(receipt.arguments()))) return null;
        String rebuilt = SnapshotEvidence.tool(json, callId, receipt.name(), receipt.status(), receipt.errorCode(),
                receipt.durationMs(), interval.path("start_time").asString(), interval.path("end_time").asString(),
                interval.path("time_zone").asString(), json.readTree(receipt.result()));
        return tool.equals(SnapshotEvidence.readExact(json, rebuilt)) ? rebuilt : null;
    }

    private boolean transparent(AgentExecution execution, TurnContextMapper.BindingRow binding,
                                TurnContextMapper.TopicResult topic, ChatMessage user, ChatMessage assistant) {
        return "TRANSPARENT_GREETING".equals(topic.effect()) && "INDEPENDENT".equals(topic.relation())
                && "ANSWER".equals(topic.resultKind()) && "ANSWER".equals(binding.resultKind()) && "TURN".equals(binding.action())
                && topic.sourceExecutionId() == null && binding.dispatchAttemptId() == null && binding.clarificationId() == null
                && binding.dispatchDigest() == null && binding.dispatchCapability() == null && noTools(execution.getToolCalls())
                && user.content().strip().matches("(?:你好|您好)[！!。]?")
                && com.shoppilot.backend.service.AgentResultEvidenceVerifier.SAFE_GREETING.equals(assistant.content())
                && assistant.sourcesJson() == null && receipts.lastSequence(execution.getId()) == 0;
    }

    private boolean noTools(String stored) {
        if (stored == null) return true;
        try {
            var calls = json.readTree(stored);
            return calls.isArray() && calls.isEmpty();
        } catch (JacksonException invalid) {
            return false;
        }
    }

    private static boolean message(Scope scope, long execution, ChatMessage message, String role, long seq) {
        return message != null && message.id() != null && Objects.equals(message.merchantId(), scope.merchantId())
                && Objects.equals(message.conversationId(), scope.conversationId()) && Objects.equals(message.executionId(), execution)
                && Objects.equals(message.seqNo(), seq) && role.equals(message.role()) && "COMPLETE".equals(message.status())
                && message.content() != null && !message.content().isBlank();
    }

    private static boolean committed(Scope scope, AgentExecution row, long id, Instant before) {
        return row != null && owned(scope, row, id) && "CHAT_API".equals(row.getExecutionSource())
                && "SUCCEEDED".equals(row.getStatus()) && row.getStartedAt() != null && row.getFinishedAt() != null
                && row.getDeadlineAt() != null && row.getFinishedAt().isBefore(row.getDeadlineAt())
                && !row.getFinishedAt().isAfter(before) && !row.getFinishedAt().isBefore(row.getStartedAt());
    }

    private static boolean owned(Scope scope, AgentExecution row, long id) {
        return Objects.equals(row.getId(), id) && Objects.equals(row.getMerchantId(), scope.merchantId())
                && Objects.equals(row.getUserId(), scope.userId()) && Objects.equals(row.getConversationId(), scope.conversationId());
    }

    private static boolean equal(byte[] actual, byte[] expected) {
        return actual != null && MessageDigest.isEqual(actual, expected);
    }

    private static boolean fields(JsonNode node, String... names) {
        return node != null && node.isObject() && node.propertyNames().equals(Set.of(names));
    }
}
