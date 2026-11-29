package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.config.AgentClientConfig;
import com.shoppilot.backend.entity.KnowledgeDocument;
import com.shoppilot.backend.service.KnowledgeIndexGrants;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@ConditionalOnProperty(name = "knowledge.index.enabled", havingValue = "true")
public class KnowledgeIndexClient {
    public static final String CHUNKING_JSON = "{\"strategy\":\"paragraph-v1\",\"size\":800,\"overlap\":100}";
    private static final Map<String, ErrorCode> FAILURES = Map.ofEntries(
            Map.entry("INDEX_FAILED", ErrorCode.INDEX_FAILED),
            Map.entry("INDEX_TIMEOUT", ErrorCode.INDEX_TIMEOUT),
            Map.entry("INDEX_CONFIG_UNAVAILABLE", ErrorCode.INDEX_CONFIG_UNAVAILABLE),
            Map.entry("MILVUS_UNAVAILABLE", ErrorCode.MILVUS_UNAVAILABLE),
            Map.entry("DOCUMENT_INVALID", ErrorCode.DOCUMENT_INVALID),
            Map.entry("DOCUMENT_NO_TEXT", ErrorCode.DOCUMENT_NO_TEXT),
            Map.entry("EMBEDDING_FAILED", ErrorCode.EMBEDDING_FAILED),
            Map.entry("AUTH_STATE_UNAVAILABLE", ErrorCode.AUTH_STATE_UNAVAILABLE),
            Map.entry("DATA_SERVICE_UNAVAILABLE", ErrorCode.DATA_SERVICE_UNAVAILABLE),
            Map.entry("EXECUTION_GRANT_INVALID", ErrorCode.EXECUTION_GRANT_INVALID),
            Map.entry("EXECUTION_SCOPE_DENIED", ErrorCode.EXECUTION_SCOPE_DENIED),
            Map.entry("ACCOUNT_DISABLED", ErrorCode.ACCOUNT_DISABLED),
            Map.entry("INDEX_ATTEMPT_CONFLICT", ErrorCode.INDEX_ATTEMPT_CONFLICT));
    private final HttpClient client;
    private final InternalServiceAuthenticator auth;
    private final KnowledgeIndexGrants grants;
    private final Clock clock;
    private final JsonMapper json;
    private final URI endpoint;

    public KnowledgeIndexClient(HttpClient client, InternalServiceAuthenticator auth, KnowledgeIndexGrants grants,
            Clock clock, JsonMapper json, @Value("${execution.agent.base-url:}") String origin) {
        this.client = client;
        this.auth = auth;
        this.grants = grants;
        this.clock = clock;
        this.json = json;
        this.endpoint = AgentClientConfig.origin(origin).resolve("/internal/v1/knowledge/index");
    }

    public Result index(KnowledgeDocument row, String rawGrant, String requestId) {
        Duration budget = Duration.between(clock.instant(), row.indexDeadlineAt);
        if (budget.isZero() || budget.isNegative()) throw new BusinessException(ErrorCode.INDEX_TIMEOUT);
        var request = HttpRequest.newBuilder(endpoint).timeout(budget)
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .header("X-Service-Key", auth.outgoingCredential()).header("X-Execution-Grant", rawGrant)
                .header("X-Request-ID", requestId).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                        Map.of("document_id", row.id.toString(), "index_attempt", row.indexAttempt,
                                "deadline_at", KnowledgeIndexGrants.time(row.indexDeadlineAt))))).build();
        try (var bounded = new AgentStreamErrorReader.BoundedBody()) {
            bounded.start();
            var call = client.sendAsync(request, ignored -> bounded);
            try {
                var response = call.get(Math.max(1, budget.toMillis()), TimeUnit.MILLISECONDS);
                List<String> contentTypes = response.headers().allValues("Content-Type");
                if (!response.headers().allValues("X-Request-ID").equals(List.of(requestId))
                        || contentTypes.size() != 1 || !contentTypes.get(0).matches("(?i)application/json(?:\\s*;\\s*charset=utf-8)?")) {
                    throw new BusinessException(ErrorCode.INDEX_FAILED);
                }
                return parse(response.statusCode(), response.body().take(), row, requestId);
            } finally {
                if (!call.isDone()) call.cancel(true);
            }
        } catch (TimeoutException exception) {
            throw new BusinessException(ErrorCode.INDEX_TIMEOUT);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.INDEX_FAILED);
        } catch (ExecutionException exception) {
            throw new BusinessException(exception.getCause() instanceof java.net.http.HttpTimeoutException
                    ? ErrorCode.INDEX_TIMEOUT : ErrorCode.INDEX_FAILED);
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.INDEX_FAILED);
        }
    }

    private Result parse(int status, byte[] payload, KnowledgeDocument row, String requestId) {
        try {
            JsonNode envelope = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(payload);
            String code = envelope.path("code").asString();
            JsonNode data = envelope.path("data");
            if (!envelope.path("requestId").isString() || !requestId.equals(envelope.path("requestId").asString())
                    || !data.path("document_id").isString() || !row.id.toString().equals(data.path("document_id").asString())
                    || !data.path("index_attempt").isIntegralNumber() || !data.path("index_attempt").canConvertToLong()
                    || row.indexAttempt != data.path("index_attempt").longValue() || !data.path("write_stopped").isBoolean()) {
                throw new BusinessException(ErrorCode.INDEX_FAILED);
            }
            boolean stopped = data.path("write_stopped").booleanValue();
            if (status != 200) {
                var error = FAILURES.get(code);
                if (error == null || error.getStatus().value() != status) {
                    throw new BusinessException(ErrorCode.INDEX_FAILED);
                }
                return new Result(0, error, stopped);
            }
            JsonNode count = data.path("chunk_count");
            if (!"OK".equals(code) || !stopped || !"READY".equals(data.path("index_status").asString())
                    || !count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() < 1 || count.intValue() > 128
                    || !json.readTree(CHUNKING_JSON).equals(data.path("chunking_config"))) {
                throw new BusinessException(ErrorCode.INDEX_FAILED);
            }
            for (var entry : grants.profile().entrySet()) {
                if (!json.valueToTree(entry.getValue()).equals(data.path(entry.getKey()))) {
                    throw new BusinessException(ErrorCode.INDEX_CONFIG_UNAVAILABLE);
                }
            }
            return new Result(count.intValue(), null, true);
        } catch (BusinessException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new BusinessException(ErrorCode.INDEX_FAILED);
        }
    }

    public record Result(int count, ErrorCode error, boolean stopped) { }
}
