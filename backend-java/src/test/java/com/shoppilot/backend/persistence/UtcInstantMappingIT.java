package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.DatabaseProbeMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import com.zaxxer.hikari.HikariDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@org.springframework.test.context.ContextConfiguration(initializers = IntegrationEndpoint.Database.class)
@ActiveProfiles("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class UtcInstantMappingIT {
    @Autowired DatabaseProbeMapper probeMapper;

    @BeforeAll
    static void reportJvmTimeZone() {
        System.out.println("UTC 映射集成测试 JVM 默认时区：" + ZoneId.systemDefault());
    }

    @BeforeAll
    static void verifyDedicatedTarget(@Autowired HikariDataSource source, @Autowired DatabaseProbeMapper mapper) {
        assertThat(source.getJdbcUrl()).startsWith(IntegrationEndpoint.url(IntegrationEndpoint.RC));
        assertThat(source.getUsername()).isEqualTo(IntegrationEndpoint.RC_USER);
        assertThat(mapper.currentDatabase()).isEqualTo(IntegrationEndpoint.RC);
        assertThat(mapper.sessionTimeZone()).isEqualTo("+00:00");
    }

    @Test
    void sendsUtcDateTimeFieldsToMySql() {
        assertThat(probeMapper.boundUtcDateTime(Instant.parse("2026-11-05T02:00:00.123Z")))
                .isEqualTo(LocalDateTime.parse("2026-11-05T02:00:00.123"));
    }

    @Test
    void interpretsFixedMySqlDateTimeAsUtcInstant() {
        assertThat(probeMapper.fixedUtcInstant()).isEqualTo(Instant.parse("2026-11-05T02:00:00.123Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-05T02:00:00.123Z", "2026-01-01T00:00:00.001Z"})
    void roundTripsMillisecondInstantThroughMySqlDateTime(String input) {
        Instant expected = Instant.parse(input);
        assertThat(probeMapper.echoUtcInstant(expected)).isEqualTo(expected);
    }

    @Test
    void preservesSqlNullsThroughMyBatis() {
        assertThat(probeMapper.echoUtcInstant(null)).isNull();
        assertThat(probeMapper.nullUtcInstant()).isNull();
    }

    @Test
    void rejectsSubMillisecondInputBeforeDatabaseConversion() {
        assertThatThrownBy(() -> probeMapper.echoUtcInstant(Instant.parse("2026-11-05T02:00:00.123456Z")))
                .hasRootCauseInstanceOf(java.sql.SQLException.class)
                .hasRootCauseMessage("时间精度不能超过 DATETIME(3) 的毫秒精度");
    }
}
