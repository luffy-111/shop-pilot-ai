package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.B33WireFixture;
import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.agent.sse.SseDecoder;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** V1.1 Batch 01 专项测试：Java 侧零信任快速路径复核、能力限制白名单与协议安全边界。 */
class V11FastPathAndErrorContractTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-12T06:00:00.000Z"), ZoneOffset.UTC);
    private static final String REQUEST_ID = B33WireFixture.done().get("requestId").stringValue();
    private static final ExecutionIdentity IDENTITY = new ExecutionIdentity(
            1L, 101L,
            new LoginSessionService.SessionIdentity(
                    "shop-pilot:auth:login:" + "a".repeat(64), "{}", 101L, 1L, "MERCHANT_ADMIN"));
    private static final AgentFinishService.ExecutionScope SCOPE =
            new AgentFinishService.ExecutionScope(701L, 801L, REQUEST_ID);

    @Test
    void sharedFastPathVectorsMatchCrossLanguageContract() throws Exception {
        Path contractPath = Path.of("..", "docs", "contracts", "v1_1_fast_path_vectors.json").normalize();
        var root = JSON.readTree(Files.readString(contractPath));
        var replies = root.get("canonical_replies");
        assertThat(replies.get("GREETING").stringValue()).isEqualTo(SimpleDialogFastPath.SAFE_GREETING);
        assertThat(replies.get("CAPABILITY").stringValue()).isEqualTo(SimpleDialogFastPath.SAFE_CAPABILITY);
        assertThat(replies.get("THANKS").stringValue()).isEqualTo(SimpleDialogFastPath.SAFE_THANKS);

        var vectors = root.get("vectors");
        assertThat(vectors.size()).isGreaterThanOrEqualTo(40);
        for (var vector : vectors) {
            String id = vector.get("id").stringValue();
            String input = vector.get("input").stringValue();
            var expectedNode = vector.get("expected");
            var matched = SimpleDialogFastPath.match(input);
            if (expectedNode.isNull()) {
                assertThat(matched).as("vector %s should not match fast path", id).isNull();
            } else {
                String expected = expectedNode.stringValue();
                assertThat(matched).as("vector %s should match %s", id, expected).isNotNull();
                assertThat(matched.name()).as("vector %s kind mismatch", id).isEqualTo(expected);
                assertThat(matched.reply()).as("vector %s reply mismatch", id)
                        .isEqualTo(replies.get(expected).stringValue());
            }
        }
    }

    @Test
    void newJavaRemainsCompatibleWithLegacyPythonDoneWithoutFastPathField() {
        var frame = B33WireFixture.done();
        assertThat(frame.get("execution_result").has("fast_path")).isFalse();
        var context = new EventValidator.TrustedContext(REQUEST_ID, "801", "701");
        var validator = new EventValidator(context, true, false);
        validator.validate(new SseDecoder.BusinessFrame("status", B33WireFixture.status(frame).put("seq", 1).toString()));
        var delta = B33WireFixture.header(frame, 2).put("text", "ok");
        validator.validate(new SseDecoder.BusinessFrame("delta", delta.toString()));
        frame.put("seq", 3);
        var done = (AgentEvent.Done) validator.validate(new SseDecoder.BusinessFrame("done", frame.toString()));
        validator.endOfInput();
        var result = (AgentEvent.RealExecutionResult) done.executionResult();
        assertThat(result.fastPath()).isNull();
        assertThat(result.modelUsage()).isNotEmpty();
    }

    @Test
    void fastPathMatchesStandaloneDialogsAndRejectsMixedBusinessRequests() {
        assertThat(SimpleDialogFastPath.match("你好？")).isEqualTo(SimpleDialogFastPath.Kind.GREETING);
        assertThat(SimpleDialogFastPath.match("Hi!")).isEqualTo(SimpleDialogFastPath.Kind.GREETING);
        assertThat(SimpleDialogFastPath.match("你是谁？")).isEqualTo(SimpleDialogFastPath.Kind.CAPABILITY);
        assertThat(SimpleDialogFastPath.match("你能做什么？")).isEqualTo(SimpleDialogFastPath.Kind.CAPABILITY);
        assertThat(SimpleDialogFastPath.match("谢谢！")).isEqualTo(SimpleDialogFastPath.Kind.THANKS);

        assertThat(SimpleDialogFastPath.match("你好，帮我查一下今天销售额")).isNull();
        assertThat(SimpleDialogFastPath.match("我的店铺现在有什么商品？")).isNull();
        assertThat(SimpleDialogFastPath.match("知识库：你好")).isNull();
    }

    @Test
    void errorMessageWhitelistAllowsKnownCapabilityMessagesAndBlocksUntrustedText() {
        assertThat(SimpleDialogFastPath.safeErrorMessage(
                ErrorCode.CAPABILITY_UNSUPPORTED, SimpleDialogFastPath.CAPABILITY_PRODUCT_MESSAGE))
                .isEqualTo(SimpleDialogFastPath.CAPABILITY_PRODUCT_MESSAGE);
        assertThat(SimpleDialogFastPath.safeErrorMessage(
                ErrorCode.MISSING_BUSINESS_PARAM, SimpleDialogFastPath.MISSING_BUSINESS_PARAM_MESSAGE))
                .isEqualTo(SimpleDialogFastPath.MISSING_BUSINESS_PARAM_MESSAGE);

        assertThat(SimpleDialogFastPath.safeErrorMessage(
                ErrorCode.CAPABILITY_UNSUPPORTED, "SELECT * FROM sys_user; stack trace"))
                .isEqualTo(ErrorCode.CAPABILITY_UNSUPPORTED.getMessage());
        assertThat(SimpleDialogFastPath.safeErrorMessage(
                ErrorCode.INTERNAL_ERROR, "java.lang.NullPointerException at internal"))
                .isEqualTo(ErrorCode.INTERNAL_ERROR.getMessage());
    }

    @Test
    void eventValidatorAcceptsZeroModelFastPathAndRejectsForgedVariants() {
        var frame = fastPathDone("CAPABILITY");
        var done = validateDone(frame, SimpleDialogFastPath.SAFE_CAPABILITY);
        var result = (AgentEvent.RealExecutionResult) done.executionResult();
        assertThat(result.fastPath()).isEqualTo("CAPABILITY");
        assertThat(result.modelUsage()).isEmpty();
        assertThat(result.toolCalls()).isEmpty();

        // 非法 fast_path 枚举必须拒绝
        var badKind = fastPathDone("PRODUCT_LIST");
        assertThatThrownBy(() -> validateDone(badKind, SimpleDialogFastPath.SAFE_GREETING))
                .isInstanceOf(EventValidator.ProtocolException.class);

        // 声称 fast_path 但附带 model_provider 必须拒绝
        var withProvider = fastPathDone("GREETING");
        ((ObjectNode) withProvider.get("execution_result")).put("model_provider", "qwen");
        assertThatThrownBy(() -> validateDone(withProvider, SimpleDialogFastPath.SAFE_GREETING))
                .isInstanceOf(EventValidator.ProtocolException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"昨天的销售额是多少？", "我的店铺现在有什么商品？", "你好，帮我查一下今天销售额"})
    void verifierRejectsForgedFastPathWhenAuthoritativeUserMessageIsBusinessQuery(String businessQuestion) {
        var verifier = verifierWithUserQuestion(businessQuestion);
        var done = validateDone(fastPathDone("GREETING"), SimpleDialogFastPath.SAFE_GREETING);
        var input = new ResultCollector.RealInput(done, SimpleDialogFastPath.SAFE_GREETING);

        assertThatThrownBy(() -> verifier.verify(IDENTITY, SCOPE, CLOCK.instant().plusSeconds(60), input, () -> false))
                .isInstanceOf(AgentResultEvidenceVerifier.EvidenceRejected.class);
        assertThatThrownBy(() -> verifier.prepareFinish(IDENTITY, SCOPE, CLOCK.instant().plusSeconds(60), done))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
    }

    @Test
    void verifierApprovesFastPathCapabilityAndPersistsExactSafeReply() {
        var verifier = verifierWithUserQuestion("你能做什么？");
        var done = validateDone(fastPathDone("CAPABILITY"), SimpleDialogFastPath.SAFE_CAPABILITY);
        var input = new ResultCollector.RealInput(done, SimpleDialogFastPath.SAFE_CAPABILITY);

        var candidate = verifier.verify(IDENTITY, SCOPE, CLOCK.instant().plusSeconds(60), input, () -> false);
        assertThat(candidate).isPresent();
        assertThat(candidate.get().answer()).isEqualTo(SimpleDialogFastPath.SAFE_CAPABILITY);
        assertThat(candidate.get().providerReports()).isEmpty();
        assertThat(candidate.get().facts()).isEmpty();

        var prepared = verifier.prepareFinish(IDENTITY, SCOPE, CLOCK.instant().plusSeconds(60), done);
        assertThat(prepared.validated().content()).isEqualTo(SimpleDialogFastPath.SAFE_CAPABILITY);
        assertThat(prepared.validated().modelUsage()).isEqualTo("[]");
        assertThat(prepared.validated().toolCalls()).isEqualTo("[]");
    }

    @Test
    void verifierPreservesFriendlyProductCapabilityErrorInPrepareFinish() {
        var verifier = verifierWithUserQuestion("我的店铺现在有什么商品？");
        var frame = B33WireFixture.done();
        frame.put("status", "FAILED");
        var result = (ObjectNode) frame.get("execution_result");
        result.putNull("model_provider").putNull("model_name").putNull("prompt_tokens").putNull("completion_tokens");
        ((ArrayNode) result.get("model_usage")).removeAll();
        ((ArrayNode) result.get("tool_calls")).removeAll();
        result.put("error_code", "CAPABILITY_UNSUPPORTED");
        result.put("error_message", SimpleDialogFastPath.CAPABILITY_PRODUCT_MESSAGE);

        var context = new EventValidator.TrustedContext(REQUEST_ID, "801", "701");
        var validator = new EventValidator(context, true, true);
        var err = B33WireFixture.header(frame, 1)
                .put("code", "CAPABILITY_UNSUPPORTED")
                .put("message", SimpleDialogFastPath.CAPABILITY_PRODUCT_MESSAGE)
                .put("retryable", false);
        frame.put("seq", 2);
        validator.validate(new SseDecoder.BusinessFrame("error", err.toString()));
        var done = (AgentEvent.Done) validator.validate(new SseDecoder.BusinessFrame("done", frame.toString()));
        validator.endOfInput();

        var prepared = verifier.prepareFinish(IDENTITY, SCOPE, CLOCK.instant().plusSeconds(60), done);
        assertThat(prepared.command().status()).isEqualTo("FAILED");
        assertThat(prepared.command().errorCode()).isEqualTo("CAPABILITY_UNSUPPORTED");
        assertThat(prepared.validated().safeError()).isEqualTo(SimpleDialogFastPath.CAPABILITY_PRODUCT_MESSAGE);
        assertThat(prepared.validated().content()).isNull();
    }

    private static AgentResultEvidenceVerifier verifierWithUserQuestion(String question) {
        var receipts = mock(AgentToolReceiptMapper.class);
        var emptyEvidence = new AgentToolReceiptMapper.EvidenceRow(
                801L, null, null, null, null, null, null, null);
        when(receipts.readEvidence(eq(1L), eq(101L), eq(701L), eq(801L), eq(REQUEST_ID), any(), anyLong()))
                .thenReturn(List.of(emptyEvidence));
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var messages = mock(ChatMessageMapper.class);
        when(messages.findRole(1L, 701L, 801L, "USER"))
                .thenReturn(new ChatMessage(10L, 1L, 701L, 801L, 1L, "USER", question, "COMPLETE", null, CLOCK.instant(), CLOCK.instant()));
        var verifier = new AgentResultEvidenceVerifier(receipts, tx, CLOCK, JSON);
        verifier.configureMessages(messages);
        return verifier;
    }

    private static ObjectNode fastPathDone(String kind) {
        var frame = B33WireFixture.done();
        frame.put("seq", 3);
        var result = (ObjectNode) frame.get("execution_result");
        result.putNull("model_provider").putNull("model_name").putNull("prompt_tokens").putNull("completion_tokens");
        ((ArrayNode) result.get("model_usage")).removeAll();
        ((ArrayNode) result.get("tool_calls")).removeAll();
        result.put("fast_path", kind);
        return frame;
    }

    private static AgentEvent.Done validateDone(ObjectNode frame, String deltaText) {
        var context = new EventValidator.TrustedContext(REQUEST_ID, "801", "701");
        var validator = new EventValidator(context, true, true);
        validator.validate(new SseDecoder.BusinessFrame("status", B33WireFixture.status(frame).put("seq", 1).toString()));
        var delta = B33WireFixture.header(frame, 2).put("text", deltaText);
        validator.validate(new SseDecoder.BusinessFrame("delta", delta.toString()));
        var done = (AgentEvent.Done) validator.validate(new SseDecoder.BusinessFrame("done", frame.toString()));
        validator.endOfInput();
        return done;
    }
}
