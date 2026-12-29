package com.shoppilot.backend.persistence;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static com.shoppilot.backend.persistence.IntegrationEndpoint.*;
import static org.assertj.core.api.Assertions.*;

class IntegrationEndpointTests {
    private final String id = UUID.randomUUID().toString();
    private final Map<String,String> env = new HashMap<>();

    IntegrationEndpointTests() {
        env.put("AUTH_TEST_ENV", "OSAKA_SSH_TEST");
        env.put("AUTH_TEST_SCOPE", "RC");
        env.put("AUTH_TEST_DB_HOST", LOOPBACK);
        env.put("AUTH_TEST_DB_PORT", "55823");
        env.put("AUTH_TEST_DB_NAME", RC);
        env.put("AUTH_TEST_DB_USERNAME", RC_USER);
        env.put("AUTH_TEST_DB_PASSWORD", UUID.randomUUID().toString());
        env.put("AUTH_TEST_DB_SERVER_UUID", id);
        env.put("AUTH_TEST_REDIS_HOST", LOOPBACK);
        env.put("AUTH_TEST_REDIS_PORT", "55824");
        env.put("AUTH_TEST_REDIS_DATABASE", "15");
        env.put("AUTH_TEST_REDIS_USERNAME", "shop_pilot_rc_redis");
        env.put("AUTH_TEST_REDIS_PASSWORD", UUID.randomUUID().toString());
        env.put("AUTH_TEST_REDIS_RUN_ID", "a".repeat(40));
    }

    private void reject() {
        assertThatIllegalStateException().isThrownBy(() -> new IntegrationEndpoint(Scope.RC, env));
    }

    @Test void redisUsesIndependentCredentials() {
        var endpoint = new IntegrationEndpoint(Scope.RC, env);
        var target = endpoint.redisFactory().getStandaloneConfiguration();
        assertThat(target.getUsername()).isEqualTo("shop_pilot_rc_redis").isNotEqualTo(endpoint.user);
        assertThat(target.getPassword().get()).isEqualTo(env.get("AUTH_TEST_REDIS_PASSWORD").toCharArray());
        assertThat(target.getDatabase()).isEqualTo(15);
    }

    @ParameterizedTest
    @ValueSource(strings = {RC_USER, AUTH_USER, "shop_pilot_auth_redis", "SHOP_PILOT_RC_REDIS", "unapproved"})
    void redisRejectsUnapprovedUserBeforeConnection(String username) {
        env.put("AUTH_TEST_REDIS_USERNAME", username);
        reject();
    }

    @Test void redisOnlyRejectsDatabaseAndRcIdentities() {
        env.put("AUTH_TEST_SCOPE", "REDIS_ONLY");
        for (String username : new String[]{AUTH_USER, RC_USER, "shop_pilot_rc_redis"}) {
            env.put("AUTH_TEST_REDIS_USERNAME", username);
            assertThatIllegalStateException().isThrownBy(() -> new IntegrationEndpoint(Scope.REDIS_ONLY, env));
        }
    }

    @Test void missingEveryRequiredFieldStopsBeforeConnection() {
        for (String key : Map.copyOf(env).keySet()) {
            String old = env.remove(key);
            reject();
            env.put(key, " ");
            reject();
            env.put(key, old);
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"shop_pilot", "shop_pilot_v1_release", "shop_pilot_lite02_test", AUTH, "mysql", "other"})
    void rejectsForeignSchema(String schema) {
        env.put("AUTH_TEST_DB_NAME", schema);
        reject();
    }

    @ParameterizedTest
    @ValueSource(strings={"localhost", "192.168.82.100", "127.0.0.1:3306", "127.0.0.1/other"})
    void rejectsUnapprovedHosts(String host) {
        for (String key : new String[]{"AUTH_TEST_DB_HOST", "AUTH_TEST_REDIS_HOST"}) {
            env.put(key, host);
            reject();
            env.put(key, LOOPBACK);
        }
    }

    @Test void noDefaultOrCrossScope() {
        assertThatIllegalStateException().isThrownBy(() -> new IntegrationEndpoint(Scope.BOOTSTRAP, Map.of()));
        assertThatIllegalStateException().isThrownBy(() -> new IntegrationEndpoint(Scope.BOOTSTRAP, env));
        for (var e : Map.of("DB_USERNAME", AUTH_USER, "DB_PORT","3306", "REDIS_PORT","6379",
                "REDIS_USERNAME","default","REDIS_DATABASE","0","ENV","production").entrySet()) {
            var key = "AUTH_TEST_" + e.getKey();
            String old = env.put(key, e.getValue());
            reject();
            env.put(key, old);
        }
    }

    @Test void bootstrapUsesOnlyExplicitAuthDatabase() {
        env.keySet().removeIf(k -> k.startsWith("AUTH_TEST_REDIS_"));
        env.put("AUTH_TEST_SCOPE","BOOTSTRAP");
        env.put("AUTH_TEST_DB_NAME", AUTH);
        env.put("AUTH_TEST_DB_USERNAME", AUTH_USER);
        var db = new IntegrationEndpoint(Scope.BOOTSTRAP, env);
        db.verifyIdentity(AUTH, AUTH_USER+"@127.0.0.1", id);
        assertThatIllegalStateException().isThrownBy(db::redisFactory);
    }

    @Test void redisOnlyChecksInstanceBeforeAcceptingClientIdentity() {
        env.put("AUTH_TEST_SCOPE", "REDIS_ONLY");
        env.keySet().removeIf(k -> k.startsWith("AUTH_TEST_DB_"));
        env.put("AUTH_TEST_REDIS_USERNAME", "shop_pilot_auth_redis");
        var endpoint = new IntegrationEndpoint(Scope.REDIS_ONLY, env);
        var conn = org.mockito.Mockito.mock(org.springframework.data.redis.connection.RedisConnection.class);
        var commands = org.mockito.Mockito.mock(org.springframework.data.redis.connection.RedisServerCommands.class);
        var info = new java.util.Properties();
        org.mockito.Mockito.when(conn.serverCommands()).thenReturn(commands);
        org.mockito.Mockito.when(commands.info("server")).thenReturn(info);
        info.setProperty("run_id", "b".repeat(40));
        assertThatIllegalStateException().isThrownBy(() -> endpoint.verifyRedis(conn));
        info.setProperty("run_id", env.get("AUTH_TEST_REDIS_RUN_ID"));
        org.mockito.Mockito.when(conn.execute("CLIENT", "INFO".getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
                .thenReturn("db=0 user=shop_pilot_auth_redis", "db=15 user=default", "db=15 user=shop_pilot_auth_redis");
        assertThatIllegalStateException().isThrownBy(() -> endpoint.verifyRedis(conn));
        assertThatIllegalStateException().isThrownBy(() -> endpoint.verifyRedis(conn));
        endpoint.verifyRedis(conn);
    }

    @Test void actualDatabaseMustMatchAllThreeBindings() {
        var db = new IntegrationEndpoint(Scope.RC, env);
        db.verifyIdentity(RC, RC_USER+"@127.0.0.1", id);
        assertThatIllegalStateException().isThrownBy(() -> db.verifyIdentity(AUTH, RC_USER+"@127.0.0.1", id));
        assertThatIllegalStateException().isThrownBy(() -> db.verifyIdentity(RC, RC_USER+"@%", id));
        assertThatIllegalStateException().isThrownBy(() -> db.verifyIdentity(RC, RC_USER+"@127.0.0.1", UUID.randomUUID().toString()));
    }

    @Test void faultsRequireExplicitEnableAndVerifiedTarget() {
        for (Class<?> type : new Class<?>[]{ExecutionPhysicalCommitIT.class, ExecutionRedisRevokeFaultIT.class}) {
            var guard = type.getAnnotation(EnabledIfSystemProperty.class);
            assertThat(guard.matches()).isEqualTo("true");
            assertThat(guard.named()).isEqualTo(type == ExecutionPhysicalCommitIT.class
                    ? "auth.test.mysql.fault" : "phase07.redis.fault");
        }
        var db = new IntegrationEndpoint(Scope.RC, env);
        assertThatIllegalStateException().isThrownBy(() -> db.mysqlFault(false));
        assertThatIllegalStateException().isThrownBy(() -> db.mysqlFault(true));
        env.put("AUTH_TEST_MYSQL_FAULT_DATABASE", AUTH);
        env.put("AUTH_TEST_MYSQL_FAULT_SERVER_UUID", id);
        assertThatIllegalStateException().isThrownBy(() -> new IntegrationEndpoint(Scope.RC, env).mysqlFault(true));
        env.put("AUTH_TEST_MYSQL_FAULT_DATABASE", RC);
        new IntegrationEndpoint(Scope.RC, env).mysqlFault(true);
    }

    @Test void redisFaultCannotReuseRegularEndpointOrRunId() {
        env.put("AUTH_TEST_SCOPE","REDIS_FAULT");
        env.put("PHASE07_REDIS_PURPOSE","DISPOSABLE");
        env.put("PHASE07_REDIS_HOST", LOOPBACK);
        env.put("PHASE07_REDIS_RUN_ID","b".repeat(40));
        env.put("PHASE07_REDIS_ADMIN_USER", "isolated");
        env.put("PHASE07_REDIS_ADMIN_PASSWORD", UUID.randomUUID().toString());
        for (String port : new String[]{"55824","6379","6380"}) {
            env.put("PHASE07_REDIS_PORT", port);
            assertThatIllegalStateException().isThrownBy(() -> redisFault(env,true));
        }
        env.put("PHASE07_REDIS_PORT","55825");
        assertThatIllegalStateException().isThrownBy(() -> redisFault(env,false));
        redisFault(env,true);
        env.put("PHASE07_REDIS_RUN_ID","a".repeat(40));
        assertThatIllegalStateException().isThrownBy(() -> redisFault(env,true));
    }
}
