package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.mapper.TurnContextMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.BindingRow;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Clock;
import java.util.List;
import java.util.Objects;

/** 销售起送许可绑定当轮原文、认领版本、调用 ID 和唯一统计区间。 */
@Service
public final class ContextSalesPermit {
    public static final String ATTEMPT_HEADER = "X-ShopPilot-Dispatch-Attempt";
    private final DispatchAdmission admission;
    private final AgentExecutionMapper executions;
    private final TurnContextMapper turns;
    private final ChatMessageMapper messages;
    private final JsonMapper json;
    private final TurnContextService contexts;

    public ContextSalesPermit(ConversationMapper conversations, AgentExecutionMapper executions,
                              TurnContextMapper turns, ChatMessageMapper messages, JsonMapper json, TurnContextService contexts,
                              Clock clock, PlatformTransactionManager manager) {
        this.admission = new DispatchAdmission(conversations, executions, turns, clock, manager);
        this.executions = executions;
        this.turns = turns;
        this.messages = messages;
        this.json = json;
        this.contexts = contexts;
    }

    public String authorize(AuthorizedExecution current, String callId, StatisticsQuery query) {
        if (!current.contextBound() || !contexts.enabled()) throw denied();
        var scope = scope(current);
        return admission.authorize(scope, current.executionId(), current.requestId(),
                DispatchAdmission.Capability.SALES_SUMMARY,
                binding -> planDigest(current, scope, binding, callId, query)).attemptId().toString();
    }

    /** 调用者已锁定会话与执行。在认领 V003 回执时重新读取许可。 */
    public void verifyLocked(AuthorizedExecution current, String attempt, String callId, StatisticsQuery query) {
        verifiedSalesTurn(current, attempt, callId, query);
    }

    /** 同一条许可的验证也向 Finish 返回 Java 重建的普通经营计划。 */
    public SalesTurnPlan verifiedSalesTurn(AuthorizedExecution current, String attempt, String callId, StatisticsQuery query) {
        if (!current.contextBound()) {
            if (attempt != null) throw denied();
            return null;
        }
        if (!contexts.enabled()) throw denied();
        var scope = scope(current);
        var binding = turns.lockBinding(scope, current.executionId());
        if (binding == null || attempt == null || !attempt.equals(binding.dispatchAttemptId())
                || !DispatchAdmission.Capability.SALES_SUMMARY.name().equals(binding.dispatchCapability())
                || binding.dispatchDigest() == null || binding.dispatchAuthorizedAt() == null) {
            throw denied();
        }
        if ("TURN".equals(binding.action())) {
            var plan = turnPlan(scope, binding, current.requestId(), query);
            if (!MessageDigest.isEqual(binding.dispatchDigest(), plan.dispatchDigest(current.requestId(), callId))) throw denied();
            return plan;
        }
        if (!MessageDigest.isEqual(binding.dispatchDigest(), digest(current, callId, query))) throw denied();
        verifyAnswer(scope, binding, current.requestId(), query);
        return null;
    }

    private byte[] planDigest(AuthorizedExecution current, Scope scope, BindingRow binding, String callId, StatisticsQuery query) {
        byte[] legacy = digest(current, callId, query);
        if ("TURN".equals(binding.action())) {
            return turnPlan(scope, binding, current.requestId(), query).dispatchDigest(current.requestId(), callId);
        }
        verifyAnswer(scope, binding, current.requestId(), query);
        return legacy;
    }

    private SalesTurnPlan turnPlan(Scope scope, BindingRow binding, String request, StatisticsQuery query) {
        var user = messages.findRole(scope.merchantId(), scope.conversationId(), binding.executionId(), "USER");
        var plan = contexts.salesTurn(scope, binding, request, user);
        if (!plan.query().equals(query)) throw denied();
        return plan;
    }

    private void verifyAnswer(Scope scope, BindingRow binding, String request, StatisticsQuery query) {
        if (!"ANSWER".equals(binding.action()) || binding.clarificationId() == null) throw denied();
        var goal = turns.lockClarification(scope, binding.clarificationId());
        if (goal == null || !"CLAIMED".equals(goal.status()) || !Objects.equals(binding.claimVersion(), goal.version())
                || !Objects.equals(goal.claimedByExecutionId(), binding.executionId())
                || !binding.turnTimeAnchor().isBefore(goal.expiresAt())) throw denied();
        var origin = executions.findOwned(scope.merchantId(), scope.userId(), scope.conversationId(), goal.originExecutionId());
        var originUser = messages.findRole(scope.merchantId(), scope.conversationId(), goal.originExecutionId(), "USER");
        if (origin == null || !"CLARIFY_REQUIRED".equals(origin.getStatus()) || !"CHAT_API".equals(origin.getExecutionSource())
                || originUser == null || !Objects.equals(originUser.id(), goal.originUserMessageId())
                || !"COMPLETE".equals(originUser.status())) throw denied();
        var confirmed = json.readTree(goal.confirmedContext());
        var slots = json.readTree(goal.missingSlots());
        if (!slots.equals(json.valueToTree(List.of("TIME_RANGE"))) || !confirmed.isObject()
                || !confirmed.propertyNames().equals(java.util.Set.of("metrics", "interval", "basis"))
                || !confirmed.get("metrics").equals(json.valueToTree(List.of("GROSS_SALES_AMOUNT")))
                || !confirmed.get("interval").isNull() || !"PAID_AT_GROSS".equals(confirmed.get("basis").stringValue())) {
            throw denied();
        }
        var user = messages.findRole(scope.merchantId(), scope.conversationId(), binding.executionId(), "USER");
        if (user == null || !Objects.equals(user.id(), binding.userMessageId())
                || !Objects.equals(user.seqNo(), binding.userSeq()) || !"COMPLETE".equals(user.status())) throw denied();
        var expectedQuery = contexts.typedPlanEnabled()
                ? TypedSalesTurnResolver.intervalForAnswer(user.content(), binding.turnTimeAnchor())
                : intervalForAnswer(user.content(), binding.turnTimeAnchor());
        if (!expectedQuery.equals(query)) throw denied();
        contexts.projection(scope, binding.executionId(), request, user.content());
    }

    static StatisticsQuery intervalForAnswer(String answer, java.time.Instant anchor) {
        if (answer == null) throw denied();
        // 首批只接受能由 Java 独立重算的上海自然日补答。
        String normalized = Normalizer.normalize(answer, Normalizer.Form.NFKC).strip().replaceFirst("[。.!！?？]+$", "").strip();
        int days = switch (normalized) {
            case "昨天", "昨日", "昨儿", "昨儿个" -> 1;
            case "前天", "前日" -> 2;
            default -> throw denied();
        };
        var zone = StatisticsQuery.BUSINESS_ZONE;
        var date = anchor.atZone(zone).toLocalDate().minusDays(days);
        return new StatisticsQuery(date.atStartOfDay(zone).toInstant(), date.plusDays(1).atStartOfDay(zone).toInstant());
    }

    private static Scope scope(AuthorizedExecution current) {
        return new Scope(current.identity().merchantId(), current.identity().userId(), current.conversationId());
    }

    private static byte[] digest(AuthorizedExecution current, String callId, StatisticsQuery query) {
        if (callId == null || callId.isEmpty() || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(callId)) {
            throw denied();
        }
        return TurnRequest.digest(TurnRequest.PROFILE, "SALES_SUMMARY", current.requestId(), callId,
                query.startTime().toString(), query.endTime().toString(), StatisticsQuery.BUSINESS_ZONE.getId());
    }

    private static BusinessException denied() {
        return new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
    }
}
