package com.shoppilot.backend.controller;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.common.auth.BearerTokens;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ApiErrorWriter;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.context.TurnContextService;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.service.AgentExecutionCoordinator;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentHttpDelivery;
import com.shoppilot.backend.service.LoginSessionService;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
public class ChatStreamController {
    private static final Set<String> FIELDS = Set.of("conversation_id", "client_request_id", "content");
    private static final long HEARTBEAT_NANOS = TimeUnit.SECONDS.toNanos(15);
    private final ObjectProvider<AgentExecutionRuntime> runtime;
    private final LoginSessionService sessions;
    private final AgentExecutionMapper executions;
    private final ChatMessageMapper messages;
    private final ApiErrorWriter errors;
    private final JsonMapper json;
    private final ObjectReader requestJson;
    private final Clock clock;
    private TurnContextService turns;
    @org.springframework.beans.factory.annotation.Value("${execution.agent.worker-mode:mock}")
    private String workerMode;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void turnContext(TurnContextService service) { turns = service; }

    public ChatStreamController(ObjectProvider<AgentExecutionRuntime> runtime, LoginSessionService sessions,
                                AgentExecutionMapper executions, ChatMessageMapper messages, ApiErrorWriter errors,
                                JsonMapper json, Clock clock) {
        this.runtime = runtime;
        this.sessions = sessions;
        this.executions = executions;
        this.messages = messages;
        this.errors = errors;
        this.json = json;
        requestJson = json.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .without(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.clock = clock;
    }

    @PostMapping(value = "/api/v1/chat/stream", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void stream(HttpServletRequest request, HttpServletResponse response) throws IOException {
        stream(request, response, false);
    }

    @PostMapping(value = "/api/v2/chat/stream", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void streamV2(HttpServletRequest request, HttpServletResponse response) throws IOException {
        stream(request, response, true);
    }

    private void stream(HttpServletRequest request, HttpServletResponse response, boolean context) throws IOException {
        var principal = LoginPrincipal.require(request);
        var command = parse(request, context);
        if (principal.demoMerchant()) sessions.requireDemoConversation(BearerTokens.read(request), command.conversationId());
        if (context && (turns == null || !turns.enabled() || !"real".equals(workerMode))) {
            throw new BusinessException(ErrorCode.AGENT_UNAVAILABLE);
        }
        var identity = ExecutionIdentity.from(principal, sessions.readIdentity(BearerTokens.read(request)));
        var active = runtime.getIfAvailable();
        if (active == null) throw new BusinessException(ErrorCode.AGENT_UNAVAILABLE);

        var delivery = new AgentHttpDelivery();
        var admission = active.begin(identity, command, delivery);
        if (!admission.accepted()) throw rejection(admission.rejection(), identity, command);

        var handle = admission.handle();
        boolean asyncOwnsOutput = false;
        try {
            var open = delivery.awaitOpen();
            if (open == null || delivery.stopping()) {
                var failure = delivery.failure();
                if (failure == null) {
                    errors.write(request, response, ErrorCode.AGENT_UNAVAILABLE, location(handle.view().scope(), context));
                } else {
                    if (failure.requestId() != null) request.setAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE, failure.requestId());
                    errors.write(request, response, failure.code(), failure.data());
                }
                return;
            }
            if (!clock.instant().isBefore(open.deadline())) {
                errors.write(request, response, ErrorCode.AGENT_TIMEOUT, location(open.scope(), context));
                return;
            }
            var async = request.startAsync(request, response);
            asyncOwnsOutput = true;
            startWriting(async, response, handle, delivery, identity, open, context);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (IOException disconnected) {
            // 容器写入失败仅证明下游无法继续交付。
        } finally {
            if (!asyncOwnsOutput) {
                handle.downstreamDisconnected();
                delivery.httpEnded();
            }
        }
    }

    private void startWriting(AsyncContext async, HttpServletResponse response, AgentExecutionRuntime.Handle handle,
                              AgentHttpDelivery delivery, ExecutionIdentity identity, AgentHttpDelivery.Open open, boolean context) {
        var containerClosing = new AtomicBoolean();
        async.addListener(new AsyncListener() {
            @Override public void onComplete(AsyncEvent event) {
                containerClosing.set(true);
                delivery.servletCompleted();
            }
            @Override public void onStartAsync(AsyncEvent event) { }
            @Override public void onTimeout(AsyncEvent event) { disconnected(); }
            @Override public void onError(AsyncEvent event) { disconnected(); }

            private void disconnected() {
                containerClosing.set(true);
                delivery.outputFailed();
                handle.downstreamDisconnected();
            }
        });
        try {
            // 执行截止与单次写入停滞分别由 Runtime 监督，不用 Servlet 总时长替代。
            async.setTimeout(0);
            var output = new ChatSseOutput(response.getOutputStream(), delivery);
            var writer = new ChatSseWriter(response, json, clock, open.scope(), output);
            async.start(() -> {
                boolean handedOff = false;
                try {
                    writer.accepted();
                    delivery.markFirstSseEvent();
                    delivery.accepted();
                    handedOff = writeEvents(writer, delivery, identity, open, context);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                } catch (IOException disconnected) {
                    // 非阻塞输出停止或客户端断开，统一交回 Runtime 清理。
                } finally {
                    finishWriting(async, handle, delivery, handedOff, containerClosing);
                }
            });
        } catch (IOException | RuntimeException failure) {
            finishWriting(async, handle, delivery, false, containerClosing);
        }
    }

    private void finishWriting(AsyncContext async, AgentExecutionRuntime.Handle handle,
                               AgentHttpDelivery delivery, boolean handedOff, AtomicBoolean containerClosing) {
        if (!handedOff) handle.downstreamDisconnected();
        delivery.writeScopeEnded();
        // 容器错误回调返回后写线程不得再操作异步上下文，仍由 onComplete 确认退出。
        if (containerClosing.get()) return;
        try {
            async.complete();
        } catch (IllegalStateException race) {
            if (!containerClosing.get()) throw race;
        }
    }

    private static Object location(AgentFinishService.ExecutionScope scope, boolean context) {
        return scope == null ? null : Map.of("execution_id", scope.executionId().toString(),
                "status_url", "/api/" + (context ? "v2" : "v1") + "/agent-executions/" + scope.executionId());
    }

    private boolean writeEvents(ChatSseWriter writer, AgentHttpDelivery delivery, ExecutionIdentity identity,
                                AgentHttpDelivery.Open open, boolean context) throws IOException, InterruptedException {
        while (true) {
            var next = delivery.next(HEARTBEAT_NANOS);
            var event = next.event();
            if (event != null) {
                writer.event(event);
                continue;
            }
            var terminal = next.terminal();
            if (terminal != null) {
                if (terminal.committedAnswer() != null && next.stopping()) return false;
                var scope = open.scope();
                Long assistant = null;
                if (terminal.outcome() == AgentExecutionCoordinator.PersistenceOutcome.COMMITTED) {
                    var message = messages.findRole(identity.merchantId(), scope.conversationId(), scope.executionId(), "ASSISTANT");
                    if (message != null) assistant = message.id();
                }
                var result = context ? terminal.outcome() == AgentExecutionCoordinator.PersistenceOutcome.COMMITTED
                        ? turns.publicResult(new Scope(identity.merchantId(), identity.userId(), scope.conversationId()),
                                scope.executionId(), clock.instant()) : new TurnContextService.PublicResult("FAILURE", null)
                        : null;
                writer.done(terminal, assistant, result);
                return true;
            }
            if (next.stopping()) return false;
            writer.heartbeat();
        }
    }

    private StartExecutionCommand parse(HttpServletRequest request, boolean context) throws IOException {
        if (request.getQueryString() != null || request.getHeader("X-Worker-Mode") != null
                || request.getHeader("X-ShopPilot-Worker-Mode") != null || request.getHeader("X-ShopPilot-Internal-SSE") != null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        JsonNode body;
        try {
            body = requestJson.readTree(new InputStreamReader(request.getInputStream(), StandardCharsets.UTF_8.newDecoder()));
        } catch (JacksonException invalidJson) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if (context) return TurnRequest.parse(body);
        if (body == null || !body.isObject() || !body.propertyNames().equals(FIELDS)
                || FIELDS.stream().anyMatch(name -> !body.get(name).isString())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        var command = new StartExecutionCommand(ReadRequest.positiveId(body.get("conversation_id").stringValue()),
                body.get("client_request_id").stringValue(), body.get("content").stringValue());
        command.validate();
        return command;
    }

    private BusinessException rejection(AgentExecutionRuntime.Rejection rejection, ExecutionIdentity identity,
                                       StartExecutionCommand command) {
        return switch (rejection) {
            case ACTIVE_LIMIT, REGISTRY_LIMIT, TASK_REJECTED -> new BusinessException(ErrorCode.RATE_LIMITED);
            case DISABLED, STOPPING -> new BusinessException(ErrorCode.AGENT_UNAVAILABLE);
            case PROTECTED_EXECUTION -> protectedConflict(identity, command);
        };
    }

    private BusinessException protectedConflict(ExecutionIdentity identity, StartExecutionCommand command) {
        // 只读定位已提交的幂等键，不能调用 Start 绕过 Runtime 的保护登记。
        var row = executions.findClient(identity.merchantId(), identity.userId(), command.conversationId(), command.clientRequestId());
        if (row == null) return new BusinessException(ErrorCode.CONVERSATION_BUSY);
        var user = messages.findRole(identity.merchantId(), command.conversationId(), row.getId(), "USER");
        if (user == null) return new BusinessException(ErrorCode.INTERNAL_ERROR);
        var scope = new Scope(identity.merchantId(), identity.userId(), command.conversationId());
        var code = command.content().equals(user.content()) && (turns == null || turns.sameRequest(scope, row.getId(), command))
                ? ErrorCode.EXECUTION_ALREADY_EXISTS : ErrorCode.REQUEST_CONTENT_CONFLICT;
        var id = row.getId().toString();
        String version = command.turn() == null ? "v1" : "v2";
        return new BusinessException(code, new AgentExecutionService.ConflictData(id, row.getStatus(), "/api/" + version + "/agent-executions/" + id));
    }
}
