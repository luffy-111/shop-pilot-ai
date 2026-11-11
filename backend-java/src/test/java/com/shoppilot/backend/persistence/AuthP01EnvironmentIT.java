package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** 启动业务服务前独立只读预检，不创建登录态、授权或数据库夹具。 */
class AuthP01EnvironmentIT {
    static final Path EVIDENCE=Path.of("target/b1-phase2");

    @Test void verifiesApprovedIdentityThenSchemaWithoutWrites() throws Exception {
        var config=new Properties();
        try(var stream=getClass().getResourceAsStream("/application-auth-integration.properties")) {
            if(stream==null)throw new IllegalStateException("缺少专用测试配置");
            config.load(stream);
        }
        var environment=new StandardEnvironment();
        String url=environment.resolveRequiredPlaceholders(config.getProperty("spring.datasource.url"));
        String user=environment.resolveRequiredPlaceholders(config.getProperty("spring.datasource.username"));
        String password=environment.resolveRequiredPlaceholders(config.getProperty("spring.datasource.password"));
        assertThat(url).startsWith("jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test?");
        assertThat(user).isEqualTo("shop_pilot_auth_test");
        var evidence=new LinkedHashMap<String,Object>();
        Class.forName("com.mysql.cj.jdbc.Driver");
        try(var connection=DriverManager.getConnection(url,user,password);var sql=connection.createStatement()) {
            sql.setQueryTimeout(5);
            try(var rows=sql.executeQuery("SELECT DATABASE(),CURRENT_USER(),VERSION(),@@session.time_zone")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("shop_pilot_auth_test");
                assertThat(rows.getString(2)).startsWith("shop_pilot_auth_test@");
                assertThat(rows.getString(3)).startsWith("8.");
                assertThat(rows.getString(4)).isEqualTo("+00:00");
                evidence.put("database",rows.getString(1));evidence.put("current_user",rows.getString(2));
                evidence.put("mysql_version",rows.getString(3));evidence.put("session_time_zone",rows.getString(4));
            }
            assertThat(config.getProperty("spring.data.redis.host")).isEqualTo("192.168.82.100");
            assertThat(config.getProperty("spring.data.redis.port")).isEqualTo("6379");
            assertThat(config.getProperty("spring.data.redis.database")).isEqualTo("15");
            var target=new RedisStandaloneConfiguration("192.168.82.100",6379);target.setDatabase(15);
            target.setPassword(environment.resolveRequiredPlaceholders(config.getProperty("spring.data.redis.password")));
            String redisUser=environment.resolveRequiredPlaceholders(config.getProperty("spring.data.redis.username"));
            if(!redisUser.isEmpty())target.setUsername(redisUser);
            var factory=new LettuceConnectionFactory(target,LettuceClientConfiguration.builder()
                    .commandTimeout(Duration.ofSeconds(5)).shutdownTimeout(Duration.ZERO).build());
            try {
                factory.afterPropertiesSet();factory.start();
                try(var redis=factory.getConnection()) {
                    assertThat(redis.ping()).isEqualTo("PONG");
                    Object info=redis.execute("CLIENT","INFO".getBytes(StandardCharsets.US_ASCII));
                    assertThat(info).isInstanceOf(String.class);
                    assertThat((String)info).containsPattern("(?:^| )db=15(?: |$)");
                    evidence.put("redis_host","192.168.82.100");evidence.put("redis_port",6379);
                    evidence.put("redis_selected_db",15);evidence.put("redis_keys_before",redis.serverCommands().dbSize());
                }
            } finally {factory.destroy();}

            var schema=new LinkedHashMap<String,Integer>();
            for(var entry:Map.of("tables","SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'",
                    "columns","SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()",
                    "execution_columns","SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_execution'").entrySet()) {
                try(var rows=sql.executeQuery(entry.getValue())){rows.next();schema.put(entry.getKey(),rows.getInt(1));}
            }
            assertThat(schema).containsEntry("tables",10).containsEntry("columns",123).containsEntry("execution_columns",23);
            try(var rows=sql.executeQuery("SELECT DATA_TYPE,CHARACTER_MAXIMUM_LENGTH,IS_NULLABLE,COLUMN_DEFAULT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_execution' AND COLUMN_NAME='execution_source'")) {
                assertThat(rows.next()).isTrue();assertThat(rows.getString(1)).isEqualTo("varchar");
                assertThat(rows.getLong(2)).isEqualTo(32);assertThat(rows.getString(3)).isEqualTo("YES");
                assertThat(rows.getObject(4)).isNull();assertThat(rows.next()).isFalse();
            }
            evidence.put("schema",schema);evidence.put("execution_source","VARCHAR(32) NULL DEFAULT NULL");
            var counts=new LinkedHashMap<String,Long>();
            for(String table:ExecutionFixture.TABLES) {
                try(var rows=sql.executeQuery("SELECT COUNT(*) FROM `"+table+"`")){rows.next();counts.put(table,rows.getLong(1));}
            }
            evidence.put("rows_before",counts);
        }
        Files.createDirectories(EVIDENCE);
        String output=JsonMapper.builder().build().writeValueAsString(evidence);
        Files.writeString(EVIDENCE.resolve("preflight.json"),output,StandardCharsets.UTF_8);
        System.out.println("P01 只读预检通过："+output);
    }
}
