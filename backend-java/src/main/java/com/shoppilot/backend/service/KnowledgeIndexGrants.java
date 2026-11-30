package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.KnowledgeIndexClient;
import tools.jackson.databind.node.ObjectNode;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.KnowledgeDocument;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "knowledge.index.enabled", havingValue = "true")
public class KnowledgeIndexGrants {
    public static final long MAX_ATTEMPT = 4294967295L;
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final DefaultRedisScript<Long> CONSUME = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('PTTL', KEYS[1]) <= 0 then return 0 end
            if redis.call('GET', KEYS[2]) ~= ARGV[2] or redis.call('PTTL', KEYS[2]) <= 0 then return 0 end
            return redis.call('DEL', KEYS[1])
            """, Long.class);
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final SecureRandom random;
    private final Clock clock;
    private final LoginAuthenticationService auth;
    private final KnowledgeDocumentMapper documents;
    private final String prefix;
    private final String configId;
    private final String collection;

    public KnowledgeIndexGrants(StringRedisTemplate redis, JsonMapper json, SecureRandom random, Clock clock,
            LoginAuthenticationService auth, KnowledgeDocumentMapper documents, @Value("${auth.redis-key-prefix}") String loginPrefix,
            @Value("${knowledge.index.config-id:}") String configId, @Value("${knowledge.index.collection:}") String collection) {
        this.redis = redis;
        this.json = json;
        this.random = random;
        this.clock = clock;
        this.auth = auth;
        this.documents = documents;
        this.prefix = loginPrefix + "knowledge:index:";
        if (!configId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}") || !collection.matches("[a-z0-9][a-z0-9_-]{0,62}")) {
            throw new IllegalArgumentException("知识索引配置无效");
        }
        this.configId = configId;
        this.collection = collection;
    }

    public String issue(ExecutionIdentity identity, KnowledgeDocument document, String requestId, Long cleanup) {
        checkIdentity(identity);
        if (!identity.merchantId().equals(document.merchantId) || !"PROCESSING".equals(document.indexStatus)
                || !UUID.fromString(requestId).toString().equals(requestId)
                || (cleanup != null && cleanup != document.indexAttempt - 1)) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        Duration ttl = Duration.between(clock.instant(), document.indexDeadlineAt);
        if (ttl.isZero() || ttl.isNegative() || ttl.compareTo(Duration.ofSeconds(120)) > 0) {
            throw new BusinessException(ErrorCode.INDEX_TIMEOUT);
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String encoded = json.writeValueAsString(new Grant(identity.session(), document.id, document.indexAttempt,
                requestId, time(document.indexDeadlineAt), cleanup, profile()));
        Boolean stored;
        try { stored = redis.opsForValue().setIfAbsent(key(raw), encoded, ttl); }
        catch (RuntimeException failure) { throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE); }
        if (!Boolean.TRUE.equals(stored)) throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
        return raw;
    }

    public Map<String, Object> context(String raw, long documentId, long attempt, String requestId) {
        if (!raw.matches("[A-Za-z0-9_-]{43}")) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        String encoded;
        try { encoded = redis.opsForValue().get(key(raw)); }
        catch (RuntimeException failure) { throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE); }
        if (encoded == null) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        Grant grant;
        try { grant = json.readValue(encoded, Grant.class); }
        catch (RuntimeException failure) { throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID); }
        if (grant.documentId() != documentId || grant.attempt() != attempt || !requestId.equals(grant.requestId())) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        var login = grant.session();
        try { checkIdentity(new ExecutionIdentity(login.merchantId(), login.userId(), login)); }
        catch (BusinessException failure) {
            if (failure.getErrorCode() == ErrorCode.AUTH_REQUIRED) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
            throw failure;
        }
        var row = documents.findOwned(login.merchantId(), documentId);
        if (row == null || row.indexAttempt != attempt || !"PROCESSING".equals(row.indexStatus)
                || !time(row.indexDeadlineAt).equals(grant.deadline()) || !clock.instant().isBefore(row.indexDeadlineAt)) {
            throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        }
        if (!profile().equals(grant.profile())) throw new BusinessException(ErrorCode.INDEX_CONFIG_UNAVAILABLE);
        Long consumed;
        try { consumed = redis.execute(CONSUME, List.of(key(raw), login.key()), encoded, login.value()); }
        catch (RuntimeException failure) { throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE); }
        if (!Long.valueOf(1).equals(consumed)) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("purpose", "INDEX");
        result.put("requestId", requestId);
        result.put("merchant_id", row.merchantId.toString());
        result.put("user_id", login.userId().toString());
        result.put("document_id", row.id.toString());
        result.put("index_attempt", row.indexAttempt);
        result.put("file_type", row.fileType);
        result.put("storage_key", row.storageKey);
        result.put("file_size", Long.toString(row.fileSize));
        result.put("content_sha256", row.contentSha256);
        result.put("deadline_at", grant.deadline());
        result.put("grant_expires_at", grant.deadline());
        result.put("allowed_actions", List.of("context.read", "knowledge.index"));
        result.put("index_config", profile());
        result.put("cleanup_attempt", grant.cleanupAttempt());
        return result;
    }

    public void checkIdentity(ExecutionIdentity identity) {
        var current = auth.authenticateSession(identity.session());
        if (!current.requireMerchantId().equals(identity.merchantId()) || !current.user().id().equals(identity.userId().toString())) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
    }

    public void revoke(String raw) {
        try { redis.delete(key(raw)); }
        catch (RuntimeException ignored) { /* 到期和文档状态仍拒绝继续获取上下文。 */ }
    }

    public void recordStopped(KnowledgeDocument document) {
        try { redis.opsForValue().set(stopKey(document), configId + "/" + collection, Duration.ofDays(7)); }
        catch (RuntimeException ignored) { /* 无证据时重索引失败关闭。 */ }
    }

    public void requireStopped(KnowledgeDocument document) {
        String proof;
        try { proof = redis.opsForValue().get(stopKey(document)); }
        catch (RuntimeException failure) { throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE); }
        if (!(configId + "/" + collection).equals(proof)) {
            throw new BusinessException(ErrorCode.INDEX_PREVIOUS_ATTEMPT_UNCERTAIN);
        }
    }

    public Map<String, Object> profile() {
        return Map.of("index_config_id", configId, "milvus_collection", collection,
                "embedding_provider", "qwen", "embedding_model", "text-embedding-v4", "embedding_dimension", 1024);
    }

    public String collection() { return collection; }
    public String storedChunkingConfig() {
        var configuration = (ObjectNode) json.readTree(KnowledgeIndexClient.CHUNKING_JSON);
        return json.writeValueAsString(configuration.put("index_config_id", configId));
    }
    public static String time(Instant value) { return value == null ? null : TIME.format(value); }

    private String key(String grant) { return prefix + "grant:" + ExecutionGrantService.digest(grant); }
    private String stopKey(KnowledgeDocument row) { return prefix + "stopped:" + row.merchantId + ":" + row.id + ":" + row.indexAttempt; }

    private record Grant(LoginSessionService.SessionIdentity session, long documentId, long attempt,
                         String requestId, String deadline, Long cleanupAttempt, Map<String, Object> profile) { }
}
