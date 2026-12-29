package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class RedisAuditAcceptanceIT {
    static final String PREFIX = "shop-pilot:test:execution:" + UUID.randomUUID() + ":";
    @RegisterExtension static final RedisTestRun.Suite suite = new RedisTestRun.Suite(PREFIX);

    @Test void absoluteExpiryRace() throws Exception {
        var endpoint = new IntegrationEndpoint(IntegrationEndpoint.Scope.RC,System.getenv());
        var factory = endpoint.redisFactory();
        factory.afterPropertiesSet();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var template = new org.springframework.data.redis.core.StringRedisTemplate(factory);
            var key = PREFIX + "grant:" + RedisTestRun.digest(UUID.randomUUID().toString());
            String value = "synthetic";
            assertThat(template.opsForValue().setIfAbsent(key, value, java.time.Duration.ofMinutes(2))).isTrue();
            assertThat(RedisGrantExpiry.apply(template, key, "different", 1)).isFalse();
            long deadline = System.currentTimeMillis() + 30000;
            assertThat(RedisGrantExpiry.apply(template, key, value, deadline)).isTrue();
            assertThat(template.opsForValue().get(key)).isEqualTo(value);
            long start = System.currentTimeMillis();
            long ttl = template.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertThat(ttl).isPositive().isBetween(deadline - System.currentTimeMillis() - 1000, deadline - start + 1000);
            var gate = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<Boolean> expire = () -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return RedisGrantExpiry.apply(template, key, value, 1);
            };
            var first = pool.submit(expire);
            var second = pool.submit(expire);
            assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
            assertThat(template.hasKey(key)).isFalse();
            assertThat(template.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(-2L);
        } finally {
            pool.shutdownNow();
            factory.destroy();
        }
    }

    @Test void physicalConnectionsAndLostReply() throws Exception {
        var run = RedisTestRun.current();
        try (var contender = new RedisAuditChannel(false)) {
            assertThatThrownBy(() -> new RedisTestRun(PREFIX).acquire(contender::call))
                    .isInstanceOf(IllegalStateException.class);
        }
        var endpoint = new IntegrationEndpoint(IntegrationEndpoint.Scope.RC,System.getenv());
        var key = PREFIX + "receipt";
        for (int i=0; i<2; i++) {
            var factory = endpoint.redisFactory();
            factory.afterPropertiesSet();
            try (var conn = factory.getConnection()) {
                endpoint.verifyRedis(conn);
                var template = new org.springframework.data.redis.core.StringRedisTemplate(factory);
                if (i == 0) template.opsForValue().setIfAbsent(key,"synthetic",java.time.Duration.ofMinutes(2));
                else assertThat(template.opsForValue().get(key)).isEqualTo("synthetic");
            } finally { factory.destroy(); }
        }
        var state = run.scan().get(key);
        assertThat(state.digest()).isEqualTo(RedisTestRun.digest("synthetic"));
        assertThat(state.pttl()).isPositive();
        // 故意不在调用方删除，交由完整扫描与精确清理复核。
    }
}
