package com.shoppilot.backend.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.SysUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class LoginSessionService {
    public static final Duration SESSION_TTL = Duration.ofHours(2);
    private static final Logger LOG = LoggerFactory.getLogger(LoginSessionService.class);
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    // 校验和撤销均比较完整值，不能因为摘要键冲突或不确定响应而误删其他登录态。
    private static final DefaultRedisScript<Long> REMAINING = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return -2 end
            return redis.call('PTTL', KEYS[1])
            """, Long.class);
    private static final DefaultRedisScript<Long> REMOVE_OWN = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;
    private final SecureRandom random;
    private final String keyPrefix;

    public LoginSessionService(StringRedisTemplate redis, JsonMapper jsonMapper, SecureRandom random,
                               @Value("${auth.redis-key-prefix}") String keyPrefix) {
        this.redis = redis;
        this.jsonMapper = jsonMapper;
        this.random = random;
        this.keyPrefix = keyPrefix;
    }

    public CreatedSession create(SysUser user, Instant issuedAt) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String key = keyPrefix + sha256(token);
        String value = jsonMapper.writeValueAsString(new StoredSession(UUID.randomUUID().toString(),
                user.id().toString(), user.merchantId() == null ? null : user.merchantId().toString(), user.role(),
                TIME.format(issuedAt)));
        CreatedSession session = new CreatedSession(token, key, value, issuedAt);
        Boolean created;
        try {
            // SET NX 与过期时间是同一条命令，禁止覆盖已存在的设备登录态。
            created = redis.opsForValue().setIfAbsent(key, value, SESSION_TTL);
        } catch (RuntimeException exception) {
            // 超时可能发生在 Redis 已接受写入之后，因此也需要条件补偿。
            revokeBestEffort(session);
            throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
        }
        if (!Boolean.TRUE.equals(created)) {
            if (created == null) {
                revokeBestEffort(session);
            }
            throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
        }
        return session;
    }

    public long remainingSeconds(CreatedSession session) {
        Long millis;
        try {
            millis = redis.execute(REMAINING, List.of(session.key()), session.value());
        } catch (RuntimeException exception) {
            throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
        }
        if (millis == null || millis < 1000 || millis > SESSION_TTL.toMillis()) {
            throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
        }
        // 返回实际剩余整秒，数据库操作耗时不会被当作额外有效期。
        return millis / 1000;
    }

    public void revokeBestEffort(CreatedSession session) {
        try {
            redis.execute(REMOVE_OWN, List.of(session.key()), session.value());
        } catch (RuntimeException exception) {
            // 不输出原始异常、密码、Token 或 Redis 连接地址；残留记录由两小时 TTL 回收。
            LOG.warn("登录态补偿失败：requestId={}，异常类型={}", MDC.get("requestId"),
                    exception.getClass().getSimpleName());
        }
    }

    private static String sha256(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("运行环境缺少 SHA-256");
        }
    }

    public record CreatedSession(String token, String key, String value, Instant issuedAt) {
        @Override
        public String toString() {
            return "CreatedSession[凭据已脱敏]";
        }
    }

    private record StoredSession(@JsonProperty("session_id") String sessionId,
                                 @JsonProperty("user_id") String userId,
                                 @JsonProperty("merchant_id") String merchantId, String role,
                                 @JsonProperty("issued_at") String issuedAt) {
    }
}
