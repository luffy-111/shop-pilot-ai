package com.shoppilot.backend.config;

import com.shoppilot.backend.common.mybatis.UtcInstantTypeHandler;
import com.shoppilot.backend.mapper.DatabaseProbeMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class PersistenceConfigurationTests {
    @Autowired HikariDataSource dataSource;
    @Autowired SqlSessionFactory sqlSessionFactory;
    @Autowired DatabaseProbeMapper probeMapper;

    @Test
    void wiresMyBatisAndUtcPoolWithoutOpeningADatabaseConnection() {
        assertThat(probeMapper).isNotNull();
        assertThat(sqlSessionFactory.getConfiguration().getEnvironment().getDataSource()).isSameAs(dataSource);
        assertThat(sqlSessionFactory.getConfiguration().hasStatement(DatabaseProbeMapper.class.getName() + ".ping"))
                .isTrue();
        assertThat(sqlSessionFactory.getConfiguration().isMapUnderscoreToCamelCase()).isTrue();
        assertThat(sqlSessionFactory.getConfiguration().getTypeHandlerRegistry().getTypeHandler(Instant.class))
                .isInstanceOf(UtcInstantTypeHandler.class);
        assertThat(sqlSessionFactory.getConfiguration().getTypeHandlerRegistry()
                .getTypeHandler(Instant.class, JdbcType.TIMESTAMP)).isInstanceOf(UtcInstantTypeHandler.class);
        assertThat(dataSource.getConnectionInitSql()).isEqualTo("SET time_zone = '+00:00'");
        assertThat(dataSource.isRunning()).isFalse();
    }
}
