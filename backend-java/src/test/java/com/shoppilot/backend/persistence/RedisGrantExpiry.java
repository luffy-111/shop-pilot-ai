package com.shoppilot.backend.persistence;

import java.util.List;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** 仅模拟本轮授权键过期。由 RedisFencedConnection 在同一脚本前检查租约。 */
final class RedisGrantExpiry {
    private static final DefaultRedisScript<Long> EXPIRE = new DefaultRedisScript<>("""
            if redis.call('GET',KEYS[1]) ~= ARGV[1] or redis.call('PTTL',KEYS[1]) <= 0 then return 0 end
            return redis.call('SET',KEYS[1],ARGV[1],'XX','PXAT',ARGV[2]) and 1 or 0
            """, Long.class);

    static boolean apply(StringRedisTemplate redis, String key, String expected, long deadline) {
        var run = RedisTestRun.current();
        IntegrationEndpoint.check(deadline > 0 && key.matches(java.util.regex.Pattern.quote(run.prefix)
                + "grant:[a-f0-9]{64}"), "过期夹具目标");
        synchronized (run) {
            run.verifyOwned(Set.of(key));
        }
        return Long.valueOf(1).equals(redis.execute(EXPIRE, List.of(key), expected, Long.toString(deadline)));
    }
}
