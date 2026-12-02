package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 启动业务服务前独立只读预检，不创建登录态、授权或数据库夹具。 */
class AuthP01EnvironmentIT {
    @Test
    void verifiesApprovedIdentityThenSchemaWithoutWrites() throws Exception {
        var target = new AuthIntegrationTarget();
        try (var connection = target.openDatabase()) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.setQueryTimeout(5);
            var redis = target.redisFactory();
            try {
                redis.afterPropertiesSet();
                redis.start();
                var evidence = P01IntegrationPreflight.verify(jdbc, redis);
                P01IntegrationPreflight.writeEvidence("preflight.json", evidence);
                System.out.println("P01 只读预检通过：" + evidence);
            } finally {
                redis.destroy();
            }
        }
    }
}
