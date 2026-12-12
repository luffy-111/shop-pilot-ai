package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.service.ExecutionRecoveryService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AgentExecutionStatusControllerTests {
    private static final String PATH = "/api/v1/agent-executions/";
    private static final String TOKEN = "A".repeat(43);
    private static final String AUTH = "Bearer " + TOKEN;
    private static final Instant NOW = Instant.parse("2026-11-21T04:00:00.000Z");
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean AgentExecutionMapper executions;
    @MockitoBean AgentToolReceiptMapper receipts;
    @MockitoBean ExecutionRecoveryService recovery;
    @MockitoBean PlatformTransactionManager transactions;
    @MockitoBean Clock clock;

    @BeforeEach
    void configure() {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(
                new UserView("31", "7", "tester", "用户", "MERCHANT_ADMIN", "ACTIVE")));
        when(clock.instant()).thenReturn(NOW);
        when(transactions.getTransaction(any(TransactionDefinition.class))).thenAnswer(call -> new SimpleTransactionStatus());
    }

    @Test
    void returnsDatabaseStateWithOnlyPublicFieldsAndTheGetTraceId() throws Exception {
        var row = new AgentExecutionMapper.StatusRow(3L, 13L, "original-client-key", "SUCCEEDED",
                NOW.minusSeconds(50).plusMillis(123), NOW.plusSeconds(130).plusMillis(123),
                NOW.minusSeconds(45).plusMillis(123), 5000L, 0L, 123L, 5L, null, null, "CHAT_API");
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row);
        when(receipts.findCompletedNamesByOwner(7L, 31L, 3L)).thenReturn(List.of("list_orders", "list_products"));
        var response = mvc.perform(get(PATH + "3").header("Authorization", AUTH)
                        .header("X-Merchant-ID", "999").header("X-User-ID", "888"))
                .andExpect(status().isOk()).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(envelope.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = envelope.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("id", "conversation_id", "client_request_id", "status",
                "started_at", "deadline_at", "finished_at", "duration_ms", "prompt_tokens", "completion_tokens",
                "assistant_message_id", "error_code", "error_message", "tool_names");
        for (var field : List.of("id", "conversation_id", "duration_ms", "prompt_tokens", "completion_tokens", "assistant_message_id")) {
            assertThat(data.get(field).isString()).as(field).isTrue();
        }
        assertThat(data.get("id").asString()).isEqualTo("3");
        assertThat(data.get("conversation_id").asString()).isEqualTo("13");
        assertThat(data.get("client_request_id").asString()).isEqualTo("original-client-key");
        assertThat(data.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(data.get("started_at").asString()).isEqualTo("2026-11-21T03:59:10.123Z");
        assertThat(data.get("deadline_at").asString()).isEqualTo("2026-11-21T04:02:10.123Z");
        assertThat(data.get("finished_at").asString()).isEqualTo("2026-11-21T03:59:15.123Z");
        assertThat(data.get("duration_ms").asString()).isEqualTo("5000");
        assertThat(data.get("prompt_tokens").asString()).isEqualTo("0");
        assertThat(data.get("completion_tokens").asString()).isEqualTo("123");
        assertThat(data.get("assistant_message_id").asString()).isEqualTo("5");
        assertThat(data.get("error_code").isNull()).isTrue();
        assertThat(data.get("error_message").isNull()).isTrue();
        var toolNames = data.get("tool_names");
        assertThat(toolNames.isArray()).isTrue();
        assertThat(toolNames.size()).isEqualTo(2);
        assertThat(toolNames.get(0).asString()).isEqualTo("list_orders");
        assertThat(toolNames.get(1).asString()).isEqualTo("list_products");
        var order = inOrder(transactions, executions, receipts);
        order.verify(transactions).getTransaction(any(TransactionDefinition.class));
        order.verify(executions).findStatusByOwner(7L, 31L, 3L);
        order.verify(receipts).findCompletedNamesByOwner(7L, 31L, 3L);
        order.verify(transactions).commit(any());
        verifyNoMoreInteractions(executions);
        verifyNoInteractions(recovery);
    }

    @ParameterizedTest
    @ValueSource(strings = {"list_products", "list_orders"})
    void returnsThePersistedReceiptNameEvenWhenTheExecutionFailed(String tool) throws Exception {
        when(executions.findStatusByOwner(7L, 31L, 3L))
                .thenReturn(row("FAILED", NOW, "CHAT_API", ErrorCode.TOOL_CALL_FAILED));
        when(receipts.findCompletedNamesByOwner(7L, 31L, 3L)).thenReturn(List.of(tool));
        mvc.perform(get(PATH + "3").header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.tool_names.length()").value(1))
                .andExpect(jsonPath("$.data.tool_names[0]").value(tool));
    }

    @Test
    void completedPlainConversationHasAnEmptyToolArray() throws Exception {
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row("SUCCEEDED", NOW, "CHAT_API", null));
        mvc.perform(get(PATH + "3").header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tool_names").isArray())
                .andExpect(jsonPath("$.data.tool_names").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "PARTIAL", "INTERRUPTED"})
    void retainsExistingTerminalStatusAndOnlyPublishesSafeErrorText(String terminal) throws Exception {
        var error = terminal.equals("INTERRUPTED") ? ErrorCode.AGENT_TIMEOUT : ErrorCode.TOOL_CALL_FAILED;
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row(terminal, NOW.minusSeconds(1), "CHAT_API", error));
        mvc.perform(get(PATH + "3").header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(terminal))
                .andExpect(jsonPath("$.data.duration_ms").value(nullValue()))
                .andExpect(jsonPath("$.data.prompt_tokens").value(nullValue()))
                .andExpect(jsonPath("$.data.completion_tokens").value(nullValue()))
                .andExpect(jsonPath("$.data.assistant_message_id").value(nullValue()))
                .andExpect(jsonPath("$.data.error_code").value(error.getCode()))
                .andExpect(jsonPath("$.data.error_message").value(error.getMessage()))
                .andExpect(jsonPath("$.data.tool_names").isEmpty())
                .andExpect(jsonPath("$.data.tool_names").isArray());
        verifyNoInteractions(recovery);
    }

    @Test
    void liveRunningHasNoInventedFinalValues() throws Exception {
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row("RUNNING", NOW.plusMillis(1), "CHAT_API", null));
        mvc.perform(get(PATH + "3").header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.finished_at").value(nullValue()))
                .andExpect(jsonPath("$.data.prompt_tokens").value(nullValue()))
                .andExpect(jsonPath("$.data.completion_tokens").value(nullValue()));
        verifyNoInteractions(recovery);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "chat_api", "CHAT_API "})
    void expiredHistoricalRowsKeepTheirAuthoritativeState(String source) throws Exception {
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row("RUNNING", NOW, source.isEmpty() ? null : source, null));
        mvc.perform(get(PATH + "3").header("Authorization", AUTH)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
        verifyNoInteractions(recovery);
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERRUPTED", "SUCCEEDED"})
    void expiredCandidateReturnsOnlyTheFreshReadAfterRecoveryOrConcurrentFinish(String terminal) throws Exception {
        var candidate = new AgentExecutionMapper.Candidate(3L, 7L, 31L, 13L, NOW);
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row("RUNNING", NOW, "CHAT_API", null),
                row(terminal, NOW, "CHAT_API", terminal.equals("INTERRUPTED") ? ErrorCode.AGENT_TIMEOUT : null));
        when(recovery.recoverSelected(List.of(candidate))).thenReturn(terminal.equals("INTERRUPTED") ? 1 : 0);
        mvc.perform(get(PATH + "3").header("Authorization", AUTH)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(terminal));
        var order = inOrder(transactions, executions, recovery);
        order.verify(transactions).getTransaction(any(TransactionDefinition.class));
        order.verify(executions).findStatusByOwner(7L, 31L, 3L);
        order.verify(transactions).commit(any());
        order.verify(recovery).recoverSelected(List.of(candidate));
        order.verify(transactions).getTransaction(any(TransactionDefinition.class));
        order.verify(executions).findStatusByOwner(7L, 31L, 3L);
        order.verify(transactions).commit(any());
        verifyNoMoreInteractions(executions, recovery);
    }

    @Test
    void cannotClaimAnUnchangedExpiredCandidateWasRecovered() throws Exception {
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row("RUNNING", NOW, "CHAT_API", null));
        mvc.perform(get(PATH + "3").header("Authorization", AUTH)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.data").value(nullValue()));
    }

    @Test
    void recoveryWithoutCommitEvidenceReturnsExisting503WithoutRepeatingTheRequest() throws Exception {
        var candidate = new AgentExecutionMapper.Candidate(3L, 7L, 31L, 13L, NOW);
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row("RUNNING", NOW, "CHAT_API", null));
        when(recovery.recoverSelected(List.of(candidate))).thenThrow(new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE));
        mvc.perform(get(PATH + "3").header("Authorization", AUTH)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.data").value(nullValue()));
        var order = inOrder(executions, recovery);
        order.verify(executions).findStatusByOwner(7L, 31L, 3L);
        order.verify(recovery).recoverSelected(List.of(candidate));
        verifyNoMoreInteractions(executions, recovery);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "1.0", "bad", "9223372036854775808"})
    void rejectsInvalidIdentifiersBeforeDatabaseAccess(String id) throws Exception {
        mvc.perform(get(PATH + id).header("Authorization", AUTH)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(executions, recovery);
    }

    @Test
    void rejectsQueryAndBodyWithoutReadingExecution() throws Exception {
        mvc.perform(get(PATH + "3").header("Authorization", AUTH).param("merchant_id", "7"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH + "3").header("Authorization", AUTH).content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(executions, recovery);
    }

    @Test
    void missingInvalidAndUnavailableBearerNeverReadExecution() throws Exception {
        mvc.perform(get(PATH + "3")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        mvc.perform(get(PATH + "3").header("Authorization", "Bearer invalid")).andExpect(status().isUnauthorized());
        doThrow(new BusinessException(ErrorCode.AUTH_REQUIRED)).when(authentication).authenticate(TOKEN);
        mvc.perform(get(PATH + "3").header("Authorization", AUTH)).andExpect(status().isUnauthorized());
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(authentication).authenticate(TOKEN);
        mvc.perform(get(PATH + "3").header("Authorization", AUTH)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
        verifyNoInteractions(executions, recovery);
    }

    @Test
    void nonexistentOrInvisibleHasTheSame404AndDatabaseFailureIs503() throws Exception {
        mvc.perform(get(PATH + "3").header("Authorization", AUTH)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenThrow(new DataAccessResourceFailureException("private JDBC detail"));
        var failed = mvc.perform(get(PATH + "3").header("Authorization", AUTH)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.data").value(nullValue())).andReturn().getResponse().getContentAsString();
        assertThat(failed).doesNotContain("private JDBC detail");
        verifyNoInteractions(recovery, receipts);
    }

    @Test
    void anotherMerchantCannotGetTheExecutionOrItsReceipts() throws Exception {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(
                new UserView("32", "8", "tester", "用户", "MERCHANT_ADMIN", "ACTIVE")));
        when(executions.findStatusByOwner(7L, 31L, 3L)).thenReturn(row("SUCCEEDED", NOW, "CHAT_API", null));
        mvc.perform(get(PATH + "3").header("Authorization", AUTH).header("X-Merchant-ID", "7"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.data").value(nullValue()));
        inOrder(executions).verify(executions).findStatusByOwner(8L, 32L, 3L);
        verifyNoMoreInteractions(executions);
        verifyNoInteractions(receipts, recovery);
    }

    private static AgentExecutionMapper.StatusRow row(String state, Instant deadline, String source, ErrorCode error) {
        return new AgentExecutionMapper.StatusRow(3L, 13L, "original-client-key", state, NOW.minusSeconds(180),
                deadline, state.equals("RUNNING") ? null : NOW, null, null, null, null,
                error == null ? null : error.name(), error == null ? null : "private error details", source);
    }
}
