package com.shoppilot.backend.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.DeserializationFeature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class ExecutionGrantService {
    public static final Duration TTL = Duration.ofSeconds(210);
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    public static final Set<String> ACTIONS = Set.of("context.read", "sales.read", "products.top.read", "refunds.read");
    public static final Set<String> CATALOG_ACTIONS = Set.of("products.read", "orders.read");
    private static final Set<String> CONTEXT_ACTIONS = Set.of("context.read", "sales.read");
    public static final String KNOWLEDGE_ACTION = "knowledge.candidates.validate";
    private static final Set<String> KNOWLEDGE_ACTIONS = Set.of(
            "context.read", "sales.read", "products.top.read", "refunds.read", KNOWLEDGE_ACTION);
    private static final Set<String> CATALOG_ENABLED_ACTIONS = Set.of(
            "context.read", "sales.read", "products.top.read", "refunds.read", "products.read", "orders.read");
    private static final Set<String> CATALOG_AND_KNOWLEDGE_ACTIONS = Set.of(
            "context.read", "sales.read", "products.top.read", "refunds.read", "products.read", "orders.read", KNOWLEDGE_ACTION);
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionGrantService.class);
    private static final DefaultRedisScript<Long> ISSUE = new DefaultRedisScript<>("""
            local ttl = redis.call('PTTL', KEYS[3])
            if ttl <= 0 or ttl > 7200000 or redis.call('GET', KEYS[3]) ~= ARGV[1] then return -1 end
            if redis.call('EXISTS', KEYS[1]) ~= 0 or redis.call('EXISTS', KEYS[2]) ~= 0 then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', 210000)
            redis.call('SET', KEYS[2], ARGV[3], 'PX', 210000)
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> VERIFY = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('GET', KEYS[2]) ~= ARGV[2] then return 0 end
            local ttl = redis.call('PTTL', KEYS[1])
            local reverseTtl = redis.call('PTTL', KEYS[2])
            local loginTtl = redis.call('PTTL', KEYS[3])
            if ttl <= 0 or ttl > 210000 or reverseTtl <= 0 or reverseTtl > 210000 then return 0 end
            if loginTtl <= 0 or loginTtl > 7200000 or redis.call('GET', KEYS[3]) ~= ARGV[3] then return 0 end
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> REMOVE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
            local value = redis.call('GET', KEYS[1])
            if value and value ~= ARGV[2] then return 0 end
            redis.call('DEL', KEYS[1], KEYS[2])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final SecureRandom random;
    private final Clock clock;
    private final LoginAuthenticationService authentication;
    private final AgentExecutionMapper executions;
    private final String prefix;
    private final String reversePrefix;
    private final String loginPrefix;
    @Value("${knowledge.retrieval.enabled:false}")
    private boolean knowledgeRetrievalEnabled;
    @Value("${execution.agent.catalog-tools.enabled:false}")
    private boolean catalogToolsEnabled;

    public ExecutionGrantService(StringRedisTemplate redis, JsonMapper json, SecureRandom random, Clock clock,
            LoginAuthenticationService authentication, AgentExecutionMapper executions,
            @Value("${execution.grant-key-prefix}") String prefix,
            @Value("${execution.grant-execution-prefix}") String reversePrefix,
            @Value("${auth.redis-key-prefix}") String loginPrefix) {
        this.redis = redis; this.json = json; this.random = random; this.clock = clock;
        this.authentication = authentication; this.executions = executions;
        if (prefix.isBlank() || reversePrefix.isBlank() || prefix.equals(reversePrefix)
                || prefix.equals(loginPrefix) || reversePrefix.equals(loginPrefix)) throw new IllegalArgumentException("授权命名空间必须独立");
        this.prefix = prefix; this.reversePrefix = reversePrefix; this.loginPrefix = loginPrefix;
    }

    public IssuedGrant issue(ExecutionIdentity identity, AgentExecution execution) {
        return issue(identity, execution, false);
    }

    public IssuedGrant issue(ExecutionIdentity identity, AgentExecution execution, boolean contextBound) {
        reauthenticate(identity);
        requireExecution(execution, identity, execution.getConversationId(), execution.getId(), execution.getRequestId());
        byte[] bytes = new byte[32]; random.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), digest = digest(raw);
        Instant now = clock.instant();
        Set<String> actions;
        if (contextBound) {
            actions = CONTEXT_ACTIONS;
        } else if (catalogToolsEnabled && knowledgeRetrievalEnabled) {
            actions = CATALOG_AND_KNOWLEDGE_ACTIONS;
        } else if (catalogToolsEnabled) {
            actions = CATALOG_ENABLED_ACTIONS;
        } else if (knowledgeRetrievalEnabled) {
            actions = KNOWLEDGE_ACTIONS;
        } else {
            actions = ACTIONS;
        }
        StoredGrant stored = new StoredGrant("CHAT", identity.merchantId(), identity.userId(), execution.getConversationId(),
                execution.getId(), execution.getRequestId(), identity.session().key().substring(loginPrefix.length()),
                identity.session(), actions.stream().sorted().toList(),
                TIME.format(now), TIME.format(now.plus(TTL)), TIME.format(execution.getDeadlineAt()));
        String value = json.writeValueAsString(stored);
        boolean mayHaveWritten = false;
        try {
            mayHaveWritten = true;
            Long result = redis.execute(ISSUE, keys(digest, stored), identity.session().value(), value, digest);
            if (result != null && result != 1) mayHaveWritten = false;
            if (!Long.valueOf(1).equals(result)) throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
            // 两个存储无法原子提交；签发后再次检查数据库，终态绝不获得新的有效授权。
            AgentExecution current = find(identity, execution.getConversationId(), execution.getId());
            requireExecution(current, identity, execution.getConversationId(), execution.getId(), execution.getRequestId());
            return new IssuedGrant(raw, execution.getId());
        } catch (RuntimeException exception) {
            if (mayHaveWritten) removeBestEffort(digest, stored, value);
            if (exception instanceof BusinessException business) throw business;
            throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
        }
    }

    public AuthorizedExecution verify(String raw, Long merchantId, Long userId, Long conversationId,
                                      Long executionId, String requestId, String action) {
        return verifyLoaded(load(raw, action), merchantId, userId, conversationId, executionId, requestId, action);
    }

    /** 身份只从服务端授权恢复，随后执行与既有入口完全相同的绑定和实时校验。 */
    public VerifiedContext verifyContext(String raw, Long executionId, Long conversationId, String requestId) {
        var loaded = load(raw, "context.read");
        var authorized = verifyInternal(loaded, conversationId, executionId, requestId, "context.read");
        return new VerifiedContext(authorized.identity().merchantId(), authorized.identity().userId(), executionId,
                conversationId, requestId, authorized.deadlineAt(), Instant.parse(loaded.stored().expiresAt()),
                loaded.stored().actions().stream()
                        .filter(action -> knowledgeRetrievalEnabled || !KNOWLEDGE_ACTION.equals(action))
                        .filter(action -> catalogToolsEnabled || !CATALOG_ACTIONS.contains(action))
                        .toList());
    }

    /** P02 不接收资源 ID，执行、会话和租户全部从授权记录恢复。 */
    public AuthorizedExecution verifySalesSummary(String raw, String requestId) {
        return verifyTool(raw, requestId, "sales.read");
    }

    /** 通用只读业务工具授权校验；强制验证动作白名单、特性开关与执行 Grant 绑定。 */
    public AuthorizedExecution verifyTool(String raw, String requestId, String action) {
        if (action == null || !isBusinessToolActionEnabled(action)) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        var loaded = load(raw, action);
        var stored = loaded.stored();
        return verifyInternal(loaded, stored.conversationId(), stored.executionId(), requestId, action);
    }

    public AuthorizedExecution verifyKnowledgeCandidates(String raw, String requestId) {
        var loaded = load(raw, KNOWLEDGE_ACTION);
        var stored = loaded.stored();
        return verifyInternal(loaded, stored.conversationId(), stored.executionId(), requestId, KNOWLEDGE_ACTION);
    }

    /** 跨 Worker 模型调用防重与派发状态校验；复用既有 CHAT 执行 Grant 的 context.read 权限，不扩展外部授权协议。 */
    public AuthorizedExecution verifyModelDispatch(String raw, String requestId) {
        var loaded = load(raw, "context.read");
        var stored = loaded.stored();
        return verifyInternal(loaded, stored.conversationId(), stored.executionId(), requestId, "context.read");
    }

    /** Finish 复核本次真实签发的授权，不保留或跨任务传递原始凭据。 */
    void verifyKnowledgeFinish(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope) {
        if (!knowledgeRetrievalEnabled) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        String digest;
        try { digest = redis.opsForValue().get(reversePrefix + scope.executionId()); }
        catch (RuntimeException failure) { throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE); }
        if (digest == null || !digest.matches("[0-9a-f]{64}")) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        var loaded = loadDigest(digest);
        if (!identity.session().equals(loaded.stored().login())) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        verifyLoaded(loaded, identity.merchantId(), identity.userId(), scope.conversationId(), scope.executionId(),
                scope.requestId(), KNOWLEDGE_ACTION);
    }

    private AuthorizedExecution verifyInternal(LoadedGrant loaded, Long conversationId, Long executionId,
                                               String requestId, String action) {
        var stored = loaded.stored();
        try {
            return verifyLoaded(loaded, stored.merchantId(), stored.userId(), conversationId,
                    executionId, requestId, action);
        } catch (BusinessException exception) {
            // 内部接口不要求 Python 提交用户 Bearer，失效登录映射为执行授权无效。
            if (exception.getErrorCode() == ErrorCode.AUTH_REQUIRED) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
            if (exception.getErrorCode() == ErrorCode.MERCHANT_SCOPE_REQUIRED) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            throw exception;
        }
    }

    private LoadedGrant load(String raw, String action) {
        if (raw == null || !raw.matches("[A-Za-z0-9_-]{43}")) {
            throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        }
        if (action == null || !(isBusinessToolActionEnabled(action)
                || (knowledgeRetrievalEnabled && KNOWLEDGE_ACTION.equals(action)))) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        return loadDigest(digest(raw));
    }

    private LoadedGrant loadDigest(String digest) {
        String value;
        try { value = redis.opsForValue().get(prefix + digest); }
        catch (RuntimeException exception) { throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE); }
        if (value == null) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        StoredGrant stored = parse(value, true);
        return new LoadedGrant(digest, value, stored);
    }

    private AuthorizedExecution verifyLoaded(LoadedGrant loaded, Long merchantId, Long userId, Long conversationId,
                                             Long executionId, String requestId, String action) {
        var stored = loaded.stored();
        if (!Objects.equals(stored.merchantId(), merchantId) || !Objects.equals(stored.userId(), userId)
                || !Objects.equals(stored.conversationId(), conversationId) || !Objects.equals(stored.executionId(), executionId)
                || !Objects.equals(stored.requestId(), requestId) || !stored.actions().contains(action)) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        atomicVerify(loaded.digest(), stored, loaded.value());
        var identity = new ExecutionIdentity(stored.merchantId(), stored.userId(), stored.login());
        reauthenticate(identity);
        var execution = find(identity, conversationId, executionId);
        requireExecution(execution, identity, conversationId, executionId, requestId);
        if (!execution.getDeadlineAt().equals(Instant.parse(stored.deadlineAt()))) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        // 覆盖数据库查询期间发生的退出或授权撤销，不延长任何 TTL。
        atomicVerify(loaded.digest(), stored, loaded.value());
        return new AuthorizedExecution(identity, executionId, conversationId, requestId, execution.getDeadlineAt(),
                CONTEXT_ACTIONS.equals(Set.copyOf(stored.actions())));
    }

    enum Revocation {
        REVOKED, CONFIRMED_ABSENT, FAILED, UNKNOWN;

        boolean confirmed() { return this == REVOKED || this == CONFIRMED_ABSENT; }
    }

    public void revoke(Long merchantId, Long userId, Long conversationId, Long executionId) {
        try {
            if (!revokeChecked(merchantId, userId, conversationId, executionId, false).confirmed()) {
                throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
            }
        } catch (BusinessException exception) { throw exception; }
        catch (RuntimeException exception) { throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE); }
    }

    Revocation revokeForRecovery(AgentExecution execution) {
        try {
            return revokeChecked(execution.getMerchantId(), execution.getUserId(), execution.getConversationId(),
                    execution.getId(), true);
        } catch (BusinessException exception) {
            return Revocation.FAILED;
        } catch (RuntimeException exception) {
            return Revocation.UNKNOWN;
        }
    }

    private Revocation revokeChecked(Long merchantId, Long userId, Long conversationId, Long executionId,
                                     boolean requireRemovalConfirmation) {
        String reverseKey = reversePrefix + executionId;
        String digest = redis.opsForValue().get(reverseKey);
        // 授权验证必须同时匹配正向记录和反向键。确认反向键不存在时，旧 Grant 已不可用。
        if (digest == null) return Revocation.CONFIRMED_ABSENT;
        if (!digest.matches("[0-9a-f]{64}")) return Revocation.FAILED;
        String key = prefix + digest;
        String value = redis.opsForValue().get(key);
        if (value != null) {
            StoredGrant stored = parse(value, false);
            if (!Objects.equals(stored.merchantId(), merchantId) || !Objects.equals(stored.userId(), userId)
                    || !Objects.equals(stored.conversationId(), conversationId) || !Objects.equals(stored.executionId(), executionId)) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
        }
        Long removed = redis.execute(REMOVE, List.of(key, reverseKey), digest, value == null ? "" : value);
        if (removed == null) return Revocation.UNKNOWN;
        if (removed == 1) return Revocation.REVOKED;
        if (value == null && !requireRemovalConfirmation) return Revocation.CONFIRMED_ABSENT;
        return Revocation.FAILED;
    }

    public boolean revokeBestEffort(AgentExecution execution) {
        try { revoke(execution.getMerchantId(), execution.getUserId(), execution.getConversationId(), execution.getId()); return true; }
        catch (RuntimeException exception) {
            LOG.warn("执行授权撤销未确认：executionId={}，异常类型={}", execution.getId(), exception.getClass().getSimpleName());
            return false;
        }
    }

    private void atomicVerify(String digest, StoredGrant stored, String value) {
        try {
            if (!Long.valueOf(1).equals(redis.execute(VERIFY, keys(digest, stored), value, digest, stored.login().value()))) {
                throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
            }
        } catch (BusinessException exception) { throw exception; }
        catch (RuntimeException exception) { throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE); }
    }

    private StoredGrant parse(String value, boolean requireActive) {
        try {
            StoredGrant stored = json.readerFor(StoredGrant.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(value);
            if (!"CHAT".equals(stored.purpose()) || !validActions(stored.actions())
                    || stored.merchantId() == null || stored.merchantId() <= 0 || stored.userId() == null || stored.userId() <= 0
                    || stored.conversationId() == null || stored.conversationId() <= 0 || stored.executionId() == null || stored.executionId() <= 0
                    || !UUID.fromString(stored.requestId()).toString().equals(stored.requestId())
                    || stored.loginDigest() == null || !stored.loginDigest().matches("[0-9a-f]{64}")
                    || stored.login() == null || !stored.login().key().equals(loginPrefix + stored.loginDigest())
                    || !Instant.parse(stored.issuedAt()).plus(TTL).equals(Instant.parse(stored.expiresAt()))
                    || (requireActive && (!clock.instant().isBefore(Instant.parse(stored.expiresAt()))
                    || !clock.instant().isBefore(Instant.parse(stored.deadlineAt()))))) throw new IllegalArgumentException();
            new ExecutionIdentity(stored.merchantId(), stored.userId(), stored.login());
            return stored;
        } catch (RuntimeException exception) { throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID); }
    }

    private boolean isBusinessToolActionEnabled(String action) {
        return ACTIONS.contains(action) || (catalogToolsEnabled && CATALOG_ACTIONS.contains(action));
    }

    private static boolean validActions(List<String> actions) {
        if (actions == null) return false;
        var profile = Set.copyOf(actions);
        return actions.size() == profile.size() && (ACTIONS.equals(profile)
                || KNOWLEDGE_ACTIONS.equals(profile)
                || CATALOG_ENABLED_ACTIONS.equals(profile)
                || CATALOG_AND_KNOWLEDGE_ACTIONS.equals(profile)
                || CONTEXT_ACTIONS.equals(profile));
    }

    private List<String> keys(String digest, StoredGrant stored) {
        return List.of(prefix + digest, reversePrefix + stored.executionId(), stored.login().key());
    }
    private AgentExecution find(ExecutionIdentity identity, Long conversationId, Long id) {
        try { return executions.findOwned(identity.merchantId(), identity.userId(), conversationId, id); }
        catch (DataAccessException exception) { throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE); }
    }
    private void reauthenticate(ExecutionIdentity identity) {
        if (!identity.session().key().startsWith(loginPrefix)) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        var current = authentication.authenticateSession(identity.session());
        if (!Objects.equals(current.requireMerchantId(), identity.merchantId()) || !current.user().id().equals(identity.userId().toString())) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
    }
    private void requireExecution(AgentExecution row, ExecutionIdentity identity, Long conversationId, Long executionId, String requestId) {
        if (row == null || !Objects.equals(row.getMerchantId(), identity.merchantId()) || !Objects.equals(row.getUserId(), identity.userId())
                || !Objects.equals(row.getConversationId(), conversationId) || !Objects.equals(row.getId(), executionId)
                || !Objects.equals(row.getRequestId(), requestId) || !"CHAT_API".equals(row.getExecutionSource())
                || !"RUNNING".equals(row.getStatus()) || row.getDeadlineAt() == null || !clock.instant().isBefore(row.getDeadlineAt())) {
            throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        }
    }
    private void removeBestEffort(String digest, StoredGrant stored, String value) {
        try { redis.execute(REMOVE, List.of(prefix + digest, reversePrefix + stored.executionId()), digest, value); }
        catch (RuntimeException exception) { LOG.warn("执行授权签发补偿未确认：executionId={}", stored.executionId()); }
    }
    public static String digest(String raw) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII))); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException("缺少 SHA-256"); }
    }

    public record IssuedGrant(@JsonIgnore String raw, Long executionId) {
        @Override public String toString() { return "IssuedGrant[授权已脱敏]"; }
    }
    public record AuthorizedExecution(@JsonIgnore ExecutionIdentity identity, Long executionId, Long conversationId,
                                      String requestId, Instant deadlineAt, boolean contextBound) {
        public AuthorizedExecution(ExecutionIdentity identity, Long executionId, Long conversationId,
                                   String requestId, Instant deadlineAt) {
            this(identity, executionId, conversationId, requestId, deadlineAt, false);
        }
    }
    public record VerifiedContext(Long merchantId, Long userId, Long executionId, Long conversationId, String requestId,
                                  Instant deadlineAt, Instant grantExpiresAt, List<String> allowedActions) { }
    private record LoadedGrant(String digest, String value, StoredGrant stored) { }
    private record StoredGrant(String purpose, Long merchantId, Long userId, Long conversationId, Long executionId, String requestId,
            String loginDigest, LoginSessionService.SessionIdentity login, List<String> actions,
            String issuedAt, String expiresAt, String deadlineAt) { }
}
