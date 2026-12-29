package com.shoppilot.backend.persistence;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.agent.sse.B33WireFixture;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.mybatis.UtcInstantTypeHandler;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.AgentExecutionCoordinator;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentResultEvidenceVerifier;
import com.shoppilot.backend.service.AgentStreamRequestFactory;
import com.shoppilot.backend.service.B33IsolatedCoordinator;
import com.shoppilot.backend.service.ExecutionGrantService;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.format.DateTimeFormatterBuilder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static com.shoppilot.backend.persistence.MySqlCommitWireFault.Mode.DROP_ACK;
import static com.shoppilot.backend.persistence.MySqlCommitWireFault.Mode.DROP_COMMAND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@org.springframework.test.context.ContextConfiguration(initializers = IntegrationEndpoint.MySqlFault.class)
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "auth.test.mysql.fault", matches = "true")
class ExecutionPhysicalCommitIT extends ExecutionFixture {
    @Autowired AgentStreamRequestFactory requests;
    @Autowired AgentResultEvidenceVerifier evidence;
    private CountDownLatch runtimeStopped;

    @Override
    @AfterEach
    void cleanup() {
        if (runtimeStopped != null) {
            try {
                // stop() 预算耗尽并不等于后台已退出。未收到回执时保留 SQL 夹具。
                assertThat(runtimeStopped.await(6, TimeUnit.SECONDS)).as("Runtime stop callback required before fixture cleanup").isTrue();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Cannot confirm Runtime ownership released before fixture cleanup", failure);
            }
        }
        super.cleanup();
    }

    @ParameterizedTest
    @EnumSource(MySqlCommitWireFault.Mode.class)
    @Timeout(30)
    void realAnswerPublicationRequiresIndependentCommitEvidence(MySqlCommitWireFault.Mode mode) throws Exception {
        var run = start("b34-physical-commit", "你好");
        long id = run.execution().getId();
        var heldDelivery = new AtomicReference<com.shoppilot.backend.service.AgentHttpDelivery>();
        var commitSqlState = new AtomicReference<String>();
        try (var wire = new MySqlCommitWireFault(mode, () -> {
            var message = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
            assertThat(message.content()).isEqualTo(AgentResultEvidenceVerifier.SAFE_GREETING);
            assertThat(heldDelivery.get().terminal()).isNull();
        })) {
            var backend = finishBackend(wire, commitSqlState);
            var finishes = B33IsolatedCoordinator.finishWithVerifier(backend.executions(), backend.verifier());
            try (var session = new B33IsolatedCoordinator(identity, run, requests, realGreeting(run), finishes, clock, evidence)) {
                heldDelivery.set(session.delivery);
                session.awaitRead();
                assertThat(session.coordinator.verifiedCandidate()).isPresent();
                assertThat(session.delivery.terminal()).isNull();
                wire.duringFinish(() -> { session.publishFinish(); return null; });
                var terminal = session.delivery.terminal();
                assertThat(terminal.outcome()).isEqualTo(switch (mode) {
                    case DROP_ACK -> AgentExecutionCoordinator.PersistenceOutcome.COMMITTED;
                    case DROP_COMMAND -> AgentExecutionCoordinator.PersistenceOutcome.ROLLED_BACK;
                    case DROP_ACK_AND_DENY_VERIFICATION -> AgentExecutionCoordinator.PersistenceOutcome.UNKNOWN;
                });
                assertThat(terminal.committedAnswer()).isEqualTo(mode == DROP_ACK
                        ? AgentResultEvidenceVerifier.SAFE_GREETING : null);
                assertThat(session.coordinator.persistSelected()).isEmpty();
                var stored = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
                if (mode == DROP_COMMAND) {
                    assertThat(stored).isNull();
                    assertThat(nextSequence()).isEqualTo(2L);
                } else {
                    assertThat(stored.content()).isEqualTo(AgentResultEvidenceVerifier.SAFE_GREETING);
                    assertThat(nextSequence()).isEqualTo(3L);
                }
            }
            wire.checkRelay();
            assertThat(wire.armCount.get()).isEqualTo(1);
            assertThat(wire.verificationWrites.get()).isZero();
            assertThat(commitSqlState.get()).startsWith("08");
        }
    }

    private AgentStreamClient realGreeting(AgentExecutionService.StartResult run) {
        var row = run.execution();
        var done = B33WireFixture.done().put("seq", 3).put("requestId", row.getRequestId())
                .put("execution_id", row.getId().toString()).put("conversation_id", row.getConversationId().toString());
        var model = (ObjectNode) done.get("execution_result");
        var calls = (ArrayNode) model.get("model_usage");
        calls.remove(0);
        ((ObjectNode) calls.get(0)).put("call_seq", 1);
        ((ArrayNode) model.get("tool_calls")).removeAll();
        String stream = B33WireFixture.wire("status", B33WireFixture.status(done))
                + B33WireFixture.wire("delta", B33WireFixture.header(done, 2).put("text", AgentResultEvidenceVerifier.SAFE_GREETING))
                + B33WireFixture.wire("done", done);
        var client = mock(AgentStreamClient.class);
        var response = mock(AgentStreamClient.StreamResponse.class);
        when(response.body()).thenReturn(new ByteArrayInputStream(stream.getBytes(StandardCharsets.UTF_8)));
        when(response.cleanup()).thenReturn(AgentStreamClient.CleanupState.CONFIRMED);
        var call = mock(AgentStreamClient.Call.class);
        when(call.open()).thenReturn(response);
        when(client.newCall(any(), any(), eq(true))).thenReturn(call);
        return client;
    }

    @ParameterizedTest
    @EnumSource(MySqlCommitWireFault.Mode.class)
    @Timeout(30)
    void finishVerifiesTheActualOutcomeAfterTheMySqlConnectionIsCut(MySqlCommitWireFault.Mode mode) throws Exception {
        var run = start("physical-commit", "故障验收");
        long id = run.execution().getId();
        String reverse = PREFIX + "reverse:" + id;
        String forward = PREFIX + "grant:" + ExecutionGrantService.digest(run.grant().raw());
        var independentlyVisible = new AtomicBoolean();
        var commitSqlState = new AtomicReference<String>();
        assertThat(redis.hasKey(reverse)).isTrue();
        assertThat(redis.hasKey(forward)).isTrue();
        assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("RUNNING");
        try (var wire = new MySqlCommitWireFault(mode, () -> {
            // 直连数据源不通过代理。在 JDBC 仍等确认时用另一连接核对已提交数据。
            assertCommitted(id);
            assertThat(redis.hasKey(reverse)).isTrue();
            assertThat(redis.hasKey(forward)).isTrue();
            independentlyVisible.set(true);
        })) {
            var finishes = finishThrough(wire, commitSqlState);
            var command = new FinishExecutionCommand(conversation, id, "SUCCEEDED", "真实提交结果😀", "COMPLETE", null,
                    null, null, "[]", "[]", null, null, null);
            if (mode == DROP_ACK) {
                var result = wire.duringFinish(() -> finishes.finish(identity, command));
                assertThat(result.execution().getStatus()).isEqualTo("SUCCEEDED");
                assertThat(result.grantRevoked()).isTrue();
            } else {
                var expected = mode == DROP_COMMAND ? AgentExecutionService.CommitOutcome.ROLLED_BACK
                        : AgentExecutionService.CommitOutcome.UNKNOWN;
                assertThatThrownBy(() -> wire.duringFinish(() -> finishes.finish(identity, command)))
                        .isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class,
                                failure -> assertThat(failure.getOutcome()).isEqualTo(expected));
            }
            wire.checkRelay();
            assertThat(wire.armCount.get()).isEqualTo(1);
            assertThat(wire.connections.get()).isEqualTo(2);
            assertThat(wire.verificationLocks.get()).isEqualTo(mode == MySqlCommitWireFault.Mode.DROP_ACK_AND_DENY_VERIFICATION ? 0 : 3);
            assertThat(wire.verificationWrites.get()).isZero();
            assertThat(wire.cut.get()).isTrue();
            assertThat(commitSqlState.get()).startsWith("08");
            if (mode == DROP_COMMAND) {
                assertThat(wire.commandForwarded.get()).isFalse();
                assertThat(wire.swallowedResponseBytes.get()).isZero();
                assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("RUNNING");
                assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNull();
                assertThat(nextSequence()).isEqualTo(2L);
            } else {
                assertThat(wire.commandForwarded.get()).isTrue();
                assertThat(wire.swallowedResponseBytes.get()).isPositive();
                assertThat(independentlyVisible.get()).isTrue();
                assertCommitted(id);
            }
            assertThat(redis.hasKey(reverse)).isEqualTo(mode != DROP_ACK);
            assertThat(redis.hasKey(forward)).isEqualTo(mode != DROP_ACK);
            System.out.printf("MySQL wire evidence: %s, original COMMIT attempts=%d, JDBC sessions=%d, "
                            + "withheld response bytes=%d, SQLSTATE=%s, pre-cut durable read=%s%n",
                    mode, wire.armCount.get(), wire.connections.get(), wire.swallowedResponseBytes.get(),
                    commitSqlState.get(), independentlyVisible.get());
        }
    }

    @Test
    @Timeout(30)
    void registryRetainsOwnershipWhileThePhysicallyCommittedFinishStillLacksItsAcknowledgement() throws Exception {
        var acknowledgementHeld = new CountDownLatch(1);
        var cutConnection = new CountDownLatch(1);
        var commitSqlState = new AtomicReference<String>();
        var executionId = new AtomicLong();
        try (var wire = new MySqlCommitWireFault(DROP_ACK, () -> {
            assertCommitted(executionId.get());
            acknowledgementHeld.countDown();
            try {
                assertThat(cutConnection.await(4, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
        })) {
            var finishes = new AgentFinishService(finishThrough(wire, commitSqlState)) {
                @Override
                public AgentExecutionService.FinishResult finishCollected(ExecutionIdentity caller, ExecutionScope scope,
                                                                           ResultCollector collector) {
                    executionId.set(scope.executionId());
                    return wire.duringFinish(() -> super.finishCollected(caller, scope, collector));
                }
            };
            var runtime = new AgentExecutionRuntime(service, requests, preparedStream(), finishes, clock);
            runtimeStopped = new CountDownLatch(1);
            try {
                runtime.start();
                var admission = runtime.begin(identity, new StartExecutionCommand(conversation, "physical-runtime", "故障验收"));
                assertThat(admission.accepted()).isTrue();
                assertThat(acknowledgementHeld.await(8, TimeUnit.SECONDS)).isTrue();
                long id = executionId.get();
                ownedExecutions.put(id, conversation);
                var handle = admission.handle();
                assertThat(handle.view().active()).isTrue();
                assertThat(handle.view().decision().persistenceOutcome())
                        .isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.IN_PROGRESS);
                assertThat(redis.hasKey(PREFIX + "reverse:" + id)).isTrue();
                cutConnection.countDown();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (runtime.counts().active() != 0 && System.nanoTime() < end) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
                }
                assertThat(runtime.counts().active()).isZero();
                assertThat(handle.view().decision().persistenceOutcome())
                        .isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.COMMITTED);
                assertThat(redis.hasKey(PREFIX + "reverse:" + id)).isFalse();
                assertThat(commitSqlState.get()).startsWith("08");
                assertThat(wire.armCount.get()).isEqualTo(1);
                assertThat(wire.verificationLocks.get()).isEqualTo(3);
                assertThat(wire.verificationWrites.get()).isZero();
                assertCommitted(id);
            } finally {
                cutConnection.countDown();
                runtime.stop(runtimeStopped::countDown);
            }
            wire.checkRelay();
        }
    }

    private AgentStreamClient preparedStream() {
        // 仅替换此用例的上游网络传输，真实协议校验、Runtime、事务和 Grant 均保留。
        var client = mock(AgentStreamClient.class);
        when(client.newCall(any(), any())).thenAnswer(invocation -> {
            var grant = (ExecutionGrantService.IssuedGrant) invocation.getArgument(1);
            var row = executionMapper.findOwned(merchant, user, conversation, grant.executionId());
            var common = Map.of("requestId", row.getRequestId(), "execution_id", row.getId().toString(),
                    "conversation_id", row.getConversationId().toString(), "timestamp",
                    new DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(row.getStartedAt()));
            var model = new LinkedHashMap<String, Object>();
            for (String key : List.of("model_provider", "model_name", "prompt_tokens", "completion_tokens",
                    "resolved_context", "error_code", "error_message")) model.put(key, null);
            model.put("model_usage", List.of());
            model.put("tool_calls", List.of());
            String events = frame(common, "status", 1, Map.of("stage", "planning", "message", "规划"))
                    + frame(common, "delta", 2, Map.of("text", "真实提交结果😀"))
                    + frame(common, "done", 3, Map.of("status", "SUCCEEDED", "execution_result", model));
            var response = mock(AgentStreamClient.StreamResponse.class);
            when(response.body()).thenReturn(new ByteArrayInputStream(events.getBytes(StandardCharsets.UTF_8)));
            when(response.cleanup()).thenReturn(AgentStreamClient.CleanupState.CONFIRMED);
            var call = mock(AgentStreamClient.Call.class);
            when(call.open()).thenReturn(response);
            when(call.cleanup()).thenReturn(AgentStreamClient.CleanupState.CONFIRMED);
            return call;
        });
        return client;
    }

    private String frame(Map<String, String> common, String type, int sequence, Map<String, ?> payload) {
        var data = new LinkedHashMap<String, Object>(common);
        data.put("seq", sequence);
        data.putAll(payload);
        return "event: " + type + "\ndata: " + json.writeValueAsString(data) + "\n\n";
    }

    private AgentExecutionService finishThrough(MySqlCommitWireFault wire, AtomicReference<String> commitSqlState)
            throws Exception {
        return finishBackend(wire, commitSqlState).executions();
    }

    private record FinishBackend(AgentExecutionService executions, AgentResultEvidenceVerifier verifier) { }

    private FinishBackend finishBackend(MySqlCommitWireFault wire, AtomicReference<String> commitSqlState)
            throws Exception {
        var target = new IntegrationEndpoint(IntegrationEndpoint.Scope.RC, System.getenv());
        var source = target.guarded(new DriverManagerDataSource(wire.jdbcUrl(dataSource.getJdbcUrl()),
                dataSource.getUsername(), dataSource.getPassword()));
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.getTypeHandlerRegistry().register(UtcInstantTypeHandler.class);
        configuration.addMapper(ConversationMapper.class);
        configuration.addMapper(AgentExecutionMapper.class);
        configuration.addMapper(ChatMessageMapper.class);
        configuration.addMapper(AgentToolReceiptMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var sql = new SqlSessionTemplate(factory.getObject());
        var transactions = new JdbcTransactionManager(source) {
            @Override
            protected RuntimeException translateException(String task, SQLException failure) {
                // 仅记录真实 JDBC COMMIT 异常，仍由原事务管理器翻译和处理。
                if ("JDBC commit".equals(task)) commitSqlState.compareAndSet(null, failure.getSQLState());
                return super.translateException(task, failure);
            }
        };
        var executions = new AgentExecutionService(sql.getMapper(ConversationMapper.class),
                sql.getMapper(AgentExecutionMapper.class), sql.getMapper(ChatMessageMapper.class),
                authentication, grants, clock, json, transactions);
        return new FinishBackend(executions,
                new AgentResultEvidenceVerifier(sql.getMapper(AgentToolReceiptMapper.class), transactions, clock, json));
    }

    private void assertCommitted(long id) {
        assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("SUCCEEDED");
        var assistant = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
        assertThat(assistant).isNotNull();
        assertThat(assistant.content()).isEqualTo("真实提交结果😀");
        assertThat(assistant.seqNo()).isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id=? AND conversation_id=? AND execution_id=? AND role='ASSISTANT'",
                Long.class, merchant, conversation, id)).isEqualTo(1L);
        assertThat(nextSequence()).isEqualTo(3L);
    }

    private Long nextSequence() {
        return jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=? AND user_id=?",
                Long.class, conversation, merchant, user);
    }
}
