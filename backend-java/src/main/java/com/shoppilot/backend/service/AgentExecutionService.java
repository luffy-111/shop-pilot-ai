package com.shoppilot.backend.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.shoppilot.backend.vo.SourceView;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.config.ExecutionConfig;
import com.shoppilot.backend.context.TurnContextService;
import com.shoppilot.backend.context.ContextSalesPermit;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Service
public class AgentExecutionService {
    @Autowired(required = false)
    private DemoPolicy demo;
    private static final Logger LOG = LoggerFactory.getLogger(AgentExecutionService.class);
    private final ConversationMapper conversations;
    private final AgentExecutionMapper executions;
    private final ChatMessageMapper messages;
    private final LoginAuthenticationService authentication;
    private final ExecutionGrantService grants;
    private final Clock clock;
    private final JsonMapper json;
    private final TransactionTemplate writes;
    private final FinishCommitVerifier commitVerifier;
    private final ExecutionRecoveryVerifier recoveryVerifier;
    private TurnContextService turns;
    private ContextSalesPermit permits;
    private ObjectProvider<AgentExecutionRuntime> recoveryRuntime;

    @Autowired(required = false)
    void turnContext(TurnContextService service, ContextSalesPermit salesPermit) { turns = service; permits = salesPermit; }

    @Autowired
    void recoveryRuntime(ObjectProvider<AgentExecutionRuntime> runtime) { recoveryRuntime = runtime; }

    public AgentExecutionService(ConversationMapper conversations, AgentExecutionMapper executions, ChatMessageMapper messages,
            LoginAuthenticationService authentication, ExecutionGrantService grants, Clock clock, JsonMapper json,
            PlatformTransactionManager manager) {
        this.conversations = conversations; this.executions = executions; this.messages = messages;
        this.authentication = authentication; this.grants = grants; this.clock = clock; this.json = json;
        writes = new TransactionTemplate(manager);
        writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        writes.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        writes.setTimeout(5);
        commitVerifier = new FinishCommitVerifier(conversations, executions, messages, json, manager);
        recoveryVerifier = new ExecutionRecoveryVerifier(conversations, executions, clock, manager);
    }

    public StartResult start(ExecutionIdentity identity, StartExecutionCommand command) {
        return start(identity, command, null);
    }

    enum StartDisposition { DEFINITIVELY_NOT_CREATED, EXISTING_EXECUTION_CONFLICT, START_OUTCOME_UNKNOWN }
    record StartAttempt(StartResult started, StartDisposition disposition, RuntimeException failure) { }
    private static final class StartProgress {
        StartDisposition disposition = StartDisposition.DEFINITIVELY_NOT_CREATED;
    }

    /** 仅提供原调用的阶段证据；异常原样交还，不改变公开 Start 或事务语义。 */
    StartAttempt startForRuntime(ExecutionIdentity identity, StartExecutionCommand command) {
        var progress = new StartProgress();
        try { return new StartAttempt(start(identity, command, progress), null, null); }
        catch (RuntimeException exception) { return new StartAttempt(null, progress.disposition, exception); }
    }

    private StartResult start(ExecutionIdentity identity, StartExecutionCommand command, StartProgress progress) {
        command.validate(); authenticate(identity);
        if (command.turn() != null && (turns == null || !turns.enabled())) {
            throw new BusinessException(ErrorCode.AGENT_UNAVAILABLE);
        }
        var scope = new Scope(identity.merchantId(), identity.userId(), command.conversationId());
        // 此后即使异常被映射为业务错误，也不能仅凭错误码推断没有创建执行。
        if (progress != null) progress.disposition = StartDisposition.START_OUTCOME_UNKNOWN;
        Outcome outcome = write(() -> {
            Conversation conversation = lockConversation(identity.merchantId(), identity.userId(), command.conversationId());
            boolean limited = demo != null && demo.lock(identity);
            List<AgentExecution> recovered = new ArrayList<>();
            // 独立事务内此前只有锁定读；取得会话锁后才建立首次一致性读快照。
            // 所有执行写入均先持有该会话锁，普通查询避免对不存在记录加间隙锁。
            var existing = executions.findClient(identity.merchantId(), identity.userId(), command.conversationId(), command.clientRequestId());
            if (existing != null) {
                existing = executions.lockOwned(identity.merchantId(), identity.userId(), command.conversationId(), existing.getId());
                if (existing == null) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
                var user = messages.findRole(identity.merchantId(), command.conversationId(), existing.getId(), "USER");
                if (user == null) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
                interruptExpired(existing, recovered);
                boolean same = command.content().equals(user.content()) && (turns == null || turns.sameRequest(scope, existing.getId(), command));
                return new Outcome(existing, same ? ErrorCode.EXECUTION_ALREADY_EXISTS : ErrorCode.REQUEST_CONTENT_CONFLICT, recovered);
            }
            AgentExecution busy = null;
            for (var running : executions.running(identity.merchantId(), identity.userId(), command.conversationId())) {
                var locked = executions.lockOwned(identity.merchantId(), identity.userId(), command.conversationId(), running.getId());
                if (locked == null) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
                if (!interruptExpired(locked, recovered)) busy = locked;
            }
            Instant now = clock.instant();
            com.shoppilot.backend.mapper.TurnContextMapper.ClarificationRow clarification;
            try {
                if (busy != null) {
                    if (turns != null && command.turn() == null) turns.prepareStart(scope, null, now);
                    return new Outcome(busy, ErrorCode.CONVERSATION_BUSY, recovered);
                }
                clarification = turns == null ? null : turns.prepareStart(scope, command.turn(), now);
            }
            catch (BusinessException denied) {
                if (progress != null) progress.disposition = StartDisposition.DEFINITIVELY_NOT_CREATED;
                throw denied;
            }
            var row = new AgentExecution();
            row.setMerchantId(identity.merchantId()); row.setUserId(identity.userId()); row.setConversationId(command.conversationId());
            row.setClientRequestId(command.clientRequestId()); row.setRequestId(UUID.randomUUID().toString()); row.setStatus("RUNNING");
            row.setStartedAt(now);
            try {
                row.setDeadlineAt(limited ? demo.deadline(now) : now.plus(ExecutionConfig.EXECUTION_LIMIT));
            } catch (BusinessException denied) {
                if (progress != null) progress.disposition = StartDisposition.DEFINITIVELY_NOT_CREATED;
                throw denied;
            }
            row.setExecutionSource("CHAT_API");
            if (executions.insert(row) != 1 || row.getId() == null || row.getId() <= 0) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            if (limited) demo.reserve(row.getId(), now);
            insertMessage(identity.merchantId(), identity.userId(), conversation, row.getId(), "USER", command.content(), "COMPLETE", null, now);
            if (command.turn() != null) turns.bind(scope, row, command,
                    messages.findRole(scope.merchantId(), scope.conversationId(), row.getId(), "USER"), clarification);
            if (command.turn() != null && command.turn().action() == com.shoppilot.backend.dto.TurnRequest.Action.ABANDON) {
                insertMessage(scope.merchantId(), scope.userId(), conversation, row.getId(), "ASSISTANT",
                        TurnContextService.ABANDONED, "COMPLETE", null, now);
                var assistant = messages.findRole(scope.merchantId(), scope.conversationId(), row.getId(), "ASSISTANT");
                var accepted = clock.instant();
                if (!accepted.isBefore(clarification.expiresAt()) || !accepted.isBefore(row.getDeadlineAt())) {
                    throw new BusinessException(ErrorCode.CLARIFICATION_EXPIRED);
                }
                turns.abandon(scope, clarification, row.getId(), assistant.id(), accepted);
                row.setFinishedAt(accepted); row.setStatus("CLARIFY_CLOSED");
                row.setDurationMs(Duration.between(now, accepted).toMillis());
                if (executions.finish(row) != 1) throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
            }
            return new Outcome(row, null, recovered);
        });
        // 先提交恢复结果，再向外映射409，避免业务异常撤销收敛写入。
        outcome.recovered().forEach(grants::revokeBestEffort);
        if (outcome.error() != null) {
            if (progress != null) progress.disposition = StartDisposition.EXISTING_EXECUTION_CONFLICT;
            throw new BusinessException(outcome.error(), ConflictData.from(outcome.execution(), command.turn() != null));
        }
        if ("CLARIFY_CLOSED".equals(outcome.execution().getStatus())) return new StartResult(outcome.execution(), null);
        try {
            var grant = command.turn() == null ? grants.issue(identity, outcome.execution()) : grants.issue(identity, outcome.execution(), true);
            return new StartResult(outcome.execution(), grant);
        } catch (RuntimeException exception) {
            compensateGrantFailure(outcome.execution());
            // 补偿可能未提交，错误只返回确定的定位，不以旧内存状态冒充数据库状态。
            String id = outcome.execution().getId().toString();
            throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE,
                    java.util.Map.of("execution_id", id, "status_url",
                            "/api/" + (command.turn() == null ? "v1" : "v2") + "/agent-executions/" + id));
        }
    }

    public FinishResult finish(ExecutionIdentity identity, FinishExecutionCommand command) {
        return finish(identity, command, null);
    }

    /** 仅供 Collector 适配层使用，原执行 requestId 必须在同一写事务的锁后核对。 */
    FinishResult finishBound(ExecutionIdentity identity, FinishExecutionCommand command, String expectedRequestId) {
        if (expectedRequestId == null) throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        return finish(identity, command, expectedRequestId);
    }

    private FinishResult finish(ExecutionIdentity identity, FinishExecutionCommand command, String expectedRequestId) {
        var validated = command.validate(json, clock); authenticate(identity);
        // V15-A 尚无独立的 Java 工具执行证据；格式合法或两份 JSON 一致都不能证明事实。
        // DTO 已将数组归一化；保留合法空值，拒绝自报调用（含失败）和经营上下文。
        if ((validated.toolCalls() != null && !"[]".equals(validated.toolCalls())) || validated.resolvedContext() != null) {
            throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        }
        return finishPrepared(identity, command.conversationId(), command.executionId(), expectedRequestId, null,
                () -> new PreparedFinish(command, validated));
    }

    FinishResult finishReal(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope, Instant deadline,
                            AgentEvent.Done done, AgentResultEvidenceVerifier evidence) {
        authenticate(identity);
        var owned = new Scope(identity.merchantId(), identity.userId(), scope.conversationId());
        if (turns != null && turns.hasBinding(owned, scope.executionId())) {
            return finishContext(identity, scope, owned, deadline, done, evidence);
        }
        if (done.contextDecision() != null) throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        return finishPrepared(identity, scope.conversationId(), scope.executionId(), scope.requestId(), deadline,
                () -> evidence.prepareFinish(identity, scope, deadline, done));
    }

    private FinishResult finishContext(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope, Scope owned,
                                      Instant deadline, AgentEvent.Done done, AgentResultEvidenceVerifier evidence) {
        var prepared = new AtomicReference<ChatMessage>();
        var commitStarted = new java.util.concurrent.atomic.AtomicBoolean();
        var pending = new FinishCommitVerifier.Pending();
        var turnEvidence = new AtomicReference<FinishCommitVerifier.TurnEvidence>();
        AgentExecution completed;
        try {
            completed = writes.execute(transaction -> {
                var conversation = lockConversation(owned.merchantId(), owned.userId(), owned.conversationId());
                var row = executions.lockOwned(owned.merchantId(), owned.userId(), owned.conversationId(), scope.executionId());
                if (row == null || !"CHAT_API".equals(row.getExecutionSource()) || !"RUNNING".equals(row.getStatus())
                        || !scope.requestId().equals(row.getRequestId()) || !deadline.equals(row.getDeadlineAt())) {
                    throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
                }
                var now = clock.instant();
                var message = messages.findRole(owned.merchantId(), owned.conversationId(), row.getId(), "USER");
                if (message == null || !now.isBefore(deadline)) throw new BusinessException(ErrorCode.AGENT_TIMEOUT);
                var binding = turns.lockBinding(owned, row.getId());
                if (binding == null || binding.resultKind() != null || !Objects.equals(message.id(), binding.userMessageId())
                        || !Objects.equals(message.seqNo(), binding.userSeq())) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
                var model = (AgentEvent.RealExecutionResult) done.executionResult();
                com.shoppilot.backend.mapper.TurnContextMapper.Snapshot snapshot = null;
                if ("CLARIFY_REQUIRED".equals(done.status())) {
                    var plan = turns.prepareClarification(owned, row.getId(), row.getRequestId(), message.content(), done.contextDecision(), now);
                    insertMessage(owned.merchantId(), owned.userId(), conversation, row.getId(), "ASSISTANT", plan.message(), "COMPLETE", null, now);
                    var assistant = messages.findRole(owned.merchantId(), owned.conversationId(), row.getId(), "ASSISTANT");
                    turns.saveClarification(owned, plan, assistant.id(), now);
                    prepared.set(assistant);
                    row.setStatus("CLARIFICATION_CLOSED".equals(plan.kind()) ? "CLARIFY_CLOSED" : "CLARIFY_REQUIRED");
                    row.setModelProvider(model.modelProvider()); row.setModelName(model.modelName());
                    row.setPromptTokens(model.promptTokens() == null ? null : Long.valueOf(model.promptTokens()));
                    row.setCompletionTokens(model.completionTokens() == null ? null : Long.valueOf(model.completionTokens()));
                } else if ("SUCCEEDED".equals(done.status())) {
                    if (model.toolCalls().size() != 1 || model.knowledge() != null) throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
                    var ref = model.toolCalls().get(0);
                    var query = StatisticsQuery.parse(ref.arguments().startTime(), ref.arguments().endTime(), ref.arguments().timeZone(), clock);
                    var plan = permits.verifiedSalesTurn(new ExecutionGrantService.AuthorizedExecution(identity, row.getId(), owned.conversationId(),
                            row.getRequestId(), deadline, true), binding.dispatchAttemptId(), ref.toolCallId(), query);
                    if (plan == null ? done.contextDecision() != null : !plan.matches(done.contextDecision())) {
                        throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
                    }
                    var goal = plan == null ? turns.requireClaim(owned, binding) : null;
                    if (plan != null) pending.begin(row, conversation.getNextMessageSeq());
                    var preparedFinish = evidence.prepareFinish(identity, scope, deadline, done,
                            plan == null ? com.shoppilot.backend.context.SalesTurnPlan.GROSS : plan.metric());
                    var finish = preparedFinish.validated();
                    insertMessage(owned.merchantId(), owned.userId(), conversation, row.getId(), "ASSISTANT",
                            finish.content(), "COMPLETE", null, now);
                    var assistant = messages.findRole(owned.merchantId(), owned.conversationId(), row.getId(), "ASSISTANT");
                    if (plan == null) turns.saveSale(owned, binding, goal, message, assistant, query, finish.toolCalls(), now);
                    else {
                        snapshot = turns.saveSalesTurn(owned, binding, plan, message, assistant, finish.toolCalls(), now);
                        pending.message(assistant);
                    }
                    prepared.set(assistant);
                    row.setStatus("SUCCEEDED");
                    row.setModelProvider(model.modelProvider()); row.setModelName(model.modelName());
                    row.setPromptTokens(finish.promptTokens()); row.setCompletionTokens(finish.completionTokens());
                    row.setModelUsage(finish.modelUsage()); row.setToolCalls(finish.toolCalls());
                } else {
                    turns.failClaim(owned, row.getId(), now);
                    touch(row, now);
                    row.setStatus("FAILED"); row.setErrorCode(model.errorCode().name()); row.setErrorMessage(model.errorCode().getMessage());
                }
                var accepted = clock.instant();
                if (!accepted.isBefore(deadline) || accepted.isBefore(row.getStartedAt())) throw new BusinessException(ErrorCode.AGENT_TIMEOUT);
                row.setFinishedAt(accepted); row.setDurationMs(Duration.between(row.getStartedAt(), accepted).toMillis());
                if (executions.finish(row) != 1) throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
                if (snapshot != null) turnEvidence.set(new FinishCommitVerifier.TurnEvidence(pending.complete(row), binding, message, snapshot));
                commitStarted.set(true);
                return row;
            });
        } catch (RuntimeException failure) {
            var expected = turnEvidence.get();
            if (expected != null) {
                var verified = commitVerifier.verifyTurn(expected, turns, clock.instant());
                if (verified.outcome() != CommitOutcome.COMMITTED) throw new CommitVerificationException(verified.outcome());
                completed = verified.execution();
            } else {
                // 保持 04-C 澄清路径的收敛行为。
                if (commitStarted.get()) throw new CommitVerificationException(CommitOutcome.UNKNOWN);
                throw failure;
            }
        }
        var assistant = prepared.get();
        return new FinishResult(completed, grants.revokeBestEffort(completed), assistant == null ? null : assistant.content());
    }

    record PreparedFinish(FinishExecutionCommand command, FinishExecutionCommand.Validated validated) { }

    private FinishResult finishPrepared(ExecutionIdentity identity, Long conversationId, Long executionId,
            String expectedRequestId, Instant expectedDeadline, Supplier<PreparedFinish> prepare) {
        var pending = new FinishCommitVerifier.Pending();
        AgentExecution result = finishWrite(pending, () -> {
            var conversation = lockConversation(identity.merchantId(), identity.userId(), conversationId);
            var row = executions.lockOwned(identity.merchantId(), identity.userId(), conversationId, executionId);
            if (row == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            if (expectedRequestId != null && !expectedRequestId.equals(row.getRequestId())) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            if (expectedDeadline != null && !expectedDeadline.equals(row.getDeadlineAt())) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            if (!"CHAT_API".equals(row.getExecutionSource())) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            pending.begin(row, conversation.getNextMessageSeq());
            if (!"RUNNING".equals(row.getStatus())) return row;
            if (interruptExpired(row, new ArrayList<>())) return row;
            var prepared = prepare.get();
            var command = prepared.command();
            var validated = prepared.validated();
            if (validated.sources() != null && !validated.sources().isEmpty()) {
                var ids = validated.sources().stream().map(source -> Long.valueOf(source.documentId())).distinct().toList();
                var documents = messages.readyDocuments(identity.merchantId(), ids);
                if (documents.size() != ids.size() || validated.sources().stream().anyMatch(source -> documents.stream().noneMatch(document ->
                        document.id().toString().equals(source.documentId()) && document.originalFilename().equals(source.originalFilename())))) {
                    throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
                }
            }
            // 必要查询后先排除已过期请求；此时刻仅用于准备消息，不是最终接受时刻。
            Instant now = clock.instant();
            if (interruptExpired(row, new ArrayList<>(), now)) return row;
            if (now.isBefore(row.getStartedAt())) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            if (validated.content() != null) {
                pending.message(insertMessage(identity.merchantId(), identity.userId(), conversation, row.getId(), "ASSISTANT", validated.content(),
                        validated.messageStatus(), validated.sourcesJson(), now));
            } else touch(row, now);
            // 必要消息及序号写入后才作最终接受判断；超时异常使上述写入整体回滚。
            Instant acceptanceTime = clock.instant();
            if (!acceptanceTime.isBefore(row.getDeadlineAt())) throw new BusinessException(ErrorCode.AGENT_TIMEOUT);
            if (acceptanceTime.isBefore(row.getStartedAt())) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            row.setStatus(command.status()); row.setFinishedAt(acceptanceTime);
            row.setDurationMs(Duration.between(row.getStartedAt(), acceptanceTime).toMillis());
            row.setModelProvider(command.modelProvider()); row.setModelName(command.modelName());
            row.setPromptTokens(validated.promptTokens()); row.setCompletionTokens(validated.completionTokens());
            row.setModelUsage(validated.modelUsage()); row.setToolCalls(validated.toolCalls()); row.setResolvedContext(validated.resolvedContext());
            row.setErrorCode(command.errorCode()); row.setErrorMessage(validated.safeError());
            // 来源、归属、状态及同一接受时刻仍由条件 UPDATE 保护；异常行数不冒充超时。
            if (executions.finish(row) != 1) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            return row;
        });
        // Redis撤销失败不能回滚已提交终态，也不能改写成功为失败。
        var assistant = pending.writtenMessage();
        String committedAnswer = expectedDeadline != null && "SUCCEEDED".equals(result.getStatus()) && assistant != null
                ? assistant.content() : null;
        var sources = committedAnswer == null || assistant.sourcesJson() == null
                ? List.<SourceView>of() : SourceView.readSnapshot(assistant.sourcesJson(), json);
        return new FinishResult(result, grants.revokeBestEffort(result), committedAnswer, sources);
    }

    /** 独立于正常 Finish 的无 done 中断事务，不重新认证已经结束或失效的原登录态。 */
    FinishResult convergeFailure(AgentFinishService.ExecutionScope scope, AgentFinishService.FailureReason reason, ResultCollector.Answer answer) {
        var pending = new FinishCommitVerifier.Pending();
        AgentExecution result = finishWrite(pending, () -> {
            // 只发现数据库归属以定位会话锁；不以此非锁定读的状态、来源或期限决定写入。
            var owner = executions.findFailureOwner(scope.executionId());
            if (owner == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            var conversation = lockConversation(owner.merchantId(), owner.userId(), scope.conversationId());
            var row = executions.lockOwned(owner.merchantId(), owner.userId(), scope.conversationId(), scope.executionId());
            if (row == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            if (!Objects.equals(row.getMerchantId(), owner.merchantId()) || !Objects.equals(row.getUserId(), owner.userId())
                    || !Objects.equals(row.getConversationId(), scope.conversationId()) || !Objects.equals(row.getId(), scope.executionId())
                    || !Objects.equals(owner.conversationId(), scope.conversationId()) || !Objects.equals(conversation.getId(), scope.conversationId())
                    || !scope.requestId().equals(row.getRequestId()) || !"CHAT_API".equals(row.getExecutionSource())) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            if (!"RUNNING".equals(row.getStatus())) {
                pending.begin(row, conversation.getNextMessageSeq());
                if (row.getStatus() != null && Set.of("SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED").contains(row.getStatus())) return row;
                throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            }
            Instant now = clock.instant();
            if (row.getStartedAt() == null || now.isBefore(row.getStartedAt()) || row.getDeadlineAt() == null) {
                throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            }
            if (reason == AgentFinishService.FailureReason.TIMEOUT && now.isBefore(row.getDeadlineAt())) {
                throw new IllegalArgumentException("Execution deadline has not elapsed");
            }
            pending.begin(row, conversation.getNextMessageSeq());
            closeFailedTurn(row, now);
            if (answer != null) {
                pending.message(insertMessage(row.getMerchantId(), row.getUserId(), conversation, row.getId(), "ASSISTANT", answer.text(), "PARTIAL", null, now));
            } else touch(row, now);
            row.setStatus("INTERRUPTED"); row.setFinishedAt(now); row.setDurationMs(null);
            row.setErrorCode(reason.errorCode().name()); row.setErrorMessage(reason.errorCode().getMessage());
            if (executions.convergeFailure(row) != 1) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            return row;
        });
        // 只有数据库事务正常提交或经新事务核实已提交后才撤销。
        return new FinishResult(result, grants.revokeBestEffort(result));
    }

    public boolean recoverOne(AgentExecutionMapper.Candidate candidate) {
        return recoverOne(candidate, null);
    }

    ExecutionRecoveryVerifier.Verification verifyRecovery(AgentExecutionMapper.Candidate candidate) {
        return recoveryVerifier.verify(candidate);
    }

    boolean recoverVerified(ExecutionRecoveryVerifier.Eligibility eligibility) {
        if (eligibility == null) throw new IllegalArgumentException("Missing recovery eligibility");
        if (!eligibility.claim()) throw new ExecutionRecoveryVerifier.QualificationUncertainException();
        return recoverOne(eligibility.candidate(), eligibility);
    }

    record RecoveryProof(Long merchantId, Long userId, Long conversationId, Long executionId, String requestId,
                         Instant deadlineAt) { }

    private boolean recoverOne(AgentExecutionMapper.Candidate candidate, ExecutionRecoveryVerifier.Eligibility eligibility) {
        var pending = new FinishCommitVerifier.Pending();
        var committed = new AtomicBoolean();
        AgentExecution recovered = recoveryWrite(pending, committed, () -> {
            var conversation = conversations.lockOwned(candidate.merchantId(), candidate.userId(), candidate.conversationId());
            if (conversation == null) return null;
            var row = executions.lockOwned(candidate.merchantId(), candidate.userId(), candidate.conversationId(), candidate.id());
            if (row == null) return null;
            if (eligibility != null && !eligibility.matches(conversation, row)) {
                throw new ExecutionRecoveryVerifier.QualificationUncertainException();
            }
            pending.begin(row, conversation.getNextMessageSeq());
            if (!interruptExpired(row, new ArrayList<>())) return null;
            return row;
        });
        if (recovered == null) return false;
        if (eligibility == null) {
            grants.revokeBestEffort(recovered);
        } else {
            if (!committed.get()) throw new CommitVerificationException(CommitOutcome.UNKNOWN);
            var revocation = grants.revokeForRecovery(recovered);
            if (revocation.confirmed()) {
                publishRecovery(new RecoveryProof(recovered.getMerchantId(), recovered.getUserId(),
                        recovered.getConversationId(), recovered.getId(), recovered.getRequestId(), recovered.getDeadlineAt()));
            } else {
                LOG.warn("恢复已提交，Grant 撤销未确认：executionId={}，结果={}", recovered.getId(), revocation);
            }
        }
        return true;
    }

    private void publishRecovery(RecoveryProof proof) {
        try {
            var runtime = recoveryRuntime == null ? null : recoveryRuntime.getIfAvailable();
            if (runtime != null) runtime.reconcileRecovery(proof);
        } catch (RuntimeException exception) {
            LOG.warn("恢复已提交，Runtime 对账未确认：executionId={}，异常类型={}",
                    proof.executionId(), exception.getClass().getSimpleName());
        }
    }

    private AgentExecution recoveryWrite(FinishCommitVerifier.Pending pending, AtomicBoolean committed,
                                         Supplier<AgentExecution> action) {
        // null 表示回调未完成；empty 表示已完成但没有适用的恢复写入。
        var completed = new AtomicReference<Optional<FinishCommitVerifier.Evidence>>();
        try {
            return writes.execute(transaction -> {
                var result = action.get();
                completed.set(result == null ? Optional.empty() : Optional.of(pending.complete(result)));
                if (result != null && transaction.isNewTransaction()
                        && TransactionSynchronizationManager.isActualTransactionActive()
                        && TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCommit() { committed.set(true); }
                    });
                }
                return result;
            });
        } catch (RuntimeException exception) {
            var evidence = completed.get();
            if (evidence != null) {
                if (evidence.isEmpty()) throw new CommitVerificationException(CommitOutcome.UNKNOWN);
                var verification = commitVerifier.verifyRecovery(evidence.get());
                if (verification.outcome() == CommitOutcome.COMMITTED) {
                    committed.set(true);
                    return verification.execution();
                }
                throw new CommitVerificationException(verification.outcome());
            }
            // 没有完整提交证据时，连接或事务异常本身不能证明回滚。
            if (exception instanceof DataAccessException || exception instanceof TransactionException) {
                throw new CommitVerificationException(CommitOutcome.UNKNOWN);
            }
            throw exception;
        }
    }

    private boolean interruptExpired(AgentExecution row, List<AgentExecution> recovered) {
        return interruptExpired(row, recovered, clock.instant());
    }

    private boolean interruptExpired(AgentExecution row, List<AgentExecution> recovered, Instant now) {
        if (!"CHAT_API".equals(row.getExecutionSource()) || !"RUNNING".equals(row.getStatus())
                || row.getDeadlineAt() == null || row.getDeadlineAt().isAfter(now)) return false;
        closeFailedTurn(row, now);
        if (executions.interrupt(row.getMerchantId(), row.getUserId(), row.getConversationId(), row.getId(), now) != 1) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
        row.setStatus("INTERRUPTED"); row.setFinishedAt(now); row.setDurationMs(null);
        row.setErrorCode("AGENT_TIMEOUT"); row.setErrorMessage(ErrorCode.AGENT_TIMEOUT.getMessage());
        touch(row, now); recovered.add(row); return true;
    }

    private void closeFailedTurn(AgentExecution row, Instant now) {
        if (turns != null) {
            turns.failClaim(new Scope(row.getMerchantId(), row.getUserId(), row.getConversationId()), row.getId(), now);
        }
    }

    private ChatMessage insertMessage(Long merchantId, Long userId, Conversation conversation, Long executionId,
            String role, String content, String status, String sources, Instant now) {
        Long seq = conversation.getNextMessageSeq();
        if (seq == null || seq <= 0 || seq == Long.MAX_VALUE) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        var message = new ChatMessage(null, merchantId, conversation.getId(), executionId, seq, role, content, status, sources, null, null);
        if (messages.insert(message) != 1 || conversations.advanceSequence(merchantId, userId, conversation.getId(), seq + 1, now) != 1) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
        conversation.setNextMessageSeq(seq + 1);
        return message;
    }
    private Conversation lockConversation(Long merchantId, Long userId, Long conversationId) {
        var conversation = conversations.lockOwned(merchantId, userId, conversationId);
        if (conversation == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        return conversation;
    }
    private void touch(AgentExecution row, Instant now) {
        if (conversations.touchOwned(row.getMerchantId(), row.getUserId(), row.getConversationId(), now) != 1) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }
    private void authenticate(ExecutionIdentity identity) {
        var principal = authentication.authenticateSession(identity.session());
        if (principal.demoMerchant() && demo == null) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        if (!Objects.equals(principal.requireMerchantId(), identity.merchantId()) || !principal.user().id().equals(identity.userId().toString())) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
    }
    private void compensateGrantFailure(AgentExecution execution) {
        try {
            write(() -> {
                lockConversation(execution.getMerchantId(), execution.getUserId(), execution.getConversationId());
                var row = executions.lockOwned(execution.getMerchantId(), execution.getUserId(), execution.getConversationId(), execution.getId());
                if (row != null && "CHAT_API".equals(row.getExecutionSource()) && "RUNNING".equals(row.getStatus())) {
                    Instant now = clock.instant();
                    closeFailedTurn(row, now);
                    row.setStatus("FAILED"); row.setFinishedAt(now);
                    row.setErrorCode("AUTH_STATE_UNAVAILABLE"); row.setErrorMessage(ErrorCode.AUTH_STATE_UNAVAILABLE.getMessage());
                    if (executions.failGrant(row) != 1) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
                    touch(row, now);
                }
                return null;
            });
        } catch (RuntimeException exception) {
            LOG.warn("执行授权失败后的数据库收敛未确认：executionId={}，异常类型={}", execution.getId(), exception.getClass().getSimpleName());
        }
        grants.revokeBestEffort(execution);
    }
    private <T> T write(java.util.function.Supplier<T> action) {
        try { return writes.execute(status -> action.get()); }
        catch (DataAccessException | TransactionException exception) { throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE); }
    }

    private AgentExecution finishWrite(FinishCommitVerifier.Pending pending, java.util.function.Supplier<AgentExecution> action) {
        var completed = new AtomicReference<FinishCommitVerifier.Evidence>();
        try {
            return writes.execute(transaction -> {
                var result = action.get();
                completed.set(pending.complete(result));
                return result;
            });
        } catch (RuntimeException exception) {
            // 只有回调已正常完成、进入提交阶段后的异常才触发核实；不重放原回调。
            if (completed.get() != null) {
                var verification = commitVerifier.verify(completed.get());
                if (verification.outcome() == CommitOutcome.COMMITTED) return verification.execution();
                throw new CommitVerificationException(verification.outcome());
            }
            if (exception instanceof DataAccessException || exception instanceof TransactionException) {
                throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
            }
            throw exception;
        }
    }

    public enum CommitOutcome { COMMITTED, ROLLED_BACK, UNKNOWN }

    /** Java 内部区分已回滚与仍不确定；沿用现有错误码，不附加正文或原始异常链。 */
    public static final class CommitVerificationException extends BusinessException {
        private static final long serialVersionUID = 1L;
        private final CommitOutcome outcome;
        private CommitVerificationException(CommitOutcome outcome) {
            super(ErrorCode.DATA_SERVICE_UNAVAILABLE); this.outcome = outcome;
        }
        public CommitOutcome getOutcome() { return outcome; }
    }

    private record Outcome(AgentExecution execution, ErrorCode error, List<AgentExecution> recovered) { }
    public record ConflictData(@JsonProperty("execution_id") String executionId, String status, @JsonProperty("status_url") String statusUrl) {
        static ConflictData from(AgentExecution row, boolean context) {
            return new ConflictData(row.getId().toString(), row.getStatus(), (context ? "/api/v2" : "/api/v1") + "/agent-executions/" + row.getId());
        }
    }
    /** 一次性 Java 交接凭据不进入 JSON，不改变 Start 写事务和 Grant 签发。 */
    public static final class StartResult {
        private final AgentExecution execution;
        private final ExecutionGrantService.IssuedGrant grant;
        private final java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
        public StartResult(AgentExecution execution, ExecutionGrantService.IssuedGrant grant) {
            this.execution = execution; this.grant = grant;
        }
        @JsonProperty("execution") public AgentExecution execution() { return execution; }
        @JsonIgnore public ExecutionGrantService.IssuedGrant grant() { return grant; }
        boolean claim() { return claimed.compareAndSet(false, true); }
        @Override public String toString() { return "StartResult[授权已脱敏]"; }
    }
    public record FinishResult(AgentExecution execution, boolean grantRevoked, @JsonIgnore String committedAnswer,
                               @JsonIgnore List<SourceView> committedSources) {
        public FinishResult(AgentExecution execution, boolean grantRevoked, String committedAnswer) {
            this(execution, grantRevoked, committedAnswer, List.of());
        }
        public FinishResult(AgentExecution execution, boolean grantRevoked) { this(execution, grantRevoked, null); }
        public FinishResult { committedSources = List.copyOf(committedSources); }
        @Override public String toString() { return "FinishResult[executionId=" + execution.getId() + ", grantRevoked=" + grantRevoked + "]"; }
    }
}
