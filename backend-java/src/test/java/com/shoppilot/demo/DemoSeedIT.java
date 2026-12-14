package com.shoppilot.demo;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.dto.LoginRequest;
import com.shoppilot.backend.service.DemoPolicy;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import com.shoppilot.backend.mapper.OrderMapper;
import com.shoppilot.backend.mapper.ProductMapper;
import com.shoppilot.backend.mapper.SysUserMapper;
import com.shoppilot.backend.service.AuthService;
import com.shoppilot.backend.service.LoginSessionService;
import jakarta.validation.Validation;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅限本机临时实例，要求专用空测试库、五次迁移和本轮随机标记。Redis 会话使用替身。 */
class DemoSeedIT {
    @Test
    void repeatSeedLoginAndReadBothTenants() throws Exception {
        int port = Integer.getInteger("demo.test.port", 0);
        assertThat(port).isBetween(49152, 65535);
        var marker = UUID.fromString(System.getProperty("demo.test.marker"));
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + port
                + "/shop_pilot_auth_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true", "root", "");
        var db = new JdbcTemplate(source);
        assertThat(db.queryForObject("SELECT marker FROM demo_test_guard", String.class)).isEqualTo(marker.toString());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM merchant", Integer.class)).isZero();
        db.update("INSERT INTO merchant (merchant_code,name,status) VALUES ('NORMAL','合成普通店','ACTIVE')");
        long other = db.queryForObject("SELECT id FROM merchant WHERE merchant_code='NORMAL'", Long.class);
        db.update("INSERT INTO product (merchant_id,sku,name,price,status) VALUES (?,'NORMAL','普通店专属',1,'ON_SALE')", other);
        db.update("INSERT INTO orders (merchant_id,order_no,status,order_amount,ordered_at) VALUES (?,'NORMAL','CREATED',1,UTC_TIMESTAMP(3))", other);
        var seed = new DemoSeed(db);
        String password = UUID.randomUUID().toString();
        var owner = seed.seed(password);
        assertThat(seed.seed(password)).isEqualTo(owner);
        assertThatThrownBy(() -> seed.seed(UUID.randomUUID().toString())).isInstanceOf(IllegalStateException.class);
        long m = owner.merchant();
        assertThat(m).isNotEqualTo(other);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM product WHERE merchant_id=?", Integer.class, m)).isEqualTo(36);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM orders WHERE merchant_id=?", Integer.class, m)).isEqualTo(360);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM refund WHERE merchant_id=?", Integer.class, m)).isEqualTo(35);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id=?", Integer.class, m)).isEqualTo(6);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM orders WHERE merchant_id=? AND paid_at IS NOT NULL AND paid_amount=0",
                Integer.class, m)).isPositive();

        var config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(ProductMapper.class);
        config.addMapper(OrderMapper.class);
        config.addMapper(SysUserMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        var sql = new SqlSessionTemplate(factory.getObject());
        var products = sql.getMapper(ProductMapper.class);
        var orders = sql.getMapper(OrderMapper.class);
        var p = products.findBySku(m, "D1-1");
        var o = orders.findByOrderNo(m, "DEMO-3");
        assertThat(products.findById(other, p.id())).isNull();
        assertThat(orders.findById(other, o.id())).isNull();
        assertThat(products.findById(m, products.findBySku(other, "NORMAL").id())).isNull();
        assertThat(orders.findById(m, orders.findByOrderNo(other, "NORMAL").id())).isNull();
        assertThat(orders.findItems(other, o.id())).isEmpty();

        // 使用合成执行记录验证真实预留表、事务锁和跨进程重读。
        var actor = new ExecutionIdentity(m, owner.user(), new LoginSessionService.SessionIdentity(
                "test:" + "0".repeat(64), "", owner.user(), m, "MERCHANT_ADMIN"));
        var policy = new DemoPolicy(db, m, owner.user(), 8, 4, 2, 45, 2, 100, 45, 10, 5);
        long execution = db.queryForObject("SELECT MIN(id) FROM agent_execution WHERE merchant_id=? AND user_id=?",
                Long.class, m, owner.user());
        var now = Instant.now();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.executeWithoutResult(status -> {
            assertThat(ReflectionTestUtils.<Boolean>invokeMethod(policy, "lock", actor)).isTrue();
            assertThat(ReflectionTestUtils.<Instant>invokeMethod(policy, "deadline", now)).isEqualTo(now.plusSeconds(45));
            ReflectionTestUtils.invokeMethod(policy, "reserve", execution, now);
        });
        var restarted = new DemoPolicy(db, m, owner.user(), 8, 4, 2, 45, 2, 100, 45, 10, 5);
        assertThat(ReflectionTestUtils.<DemoPolicy.Limits>invokeMethod(restarted, "limits", m, owner.user(), execution))
                .isEqualTo(new DemoPolicy.Limits(4, 2));
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(restarted, "deadline", now))
                .isInstanceOf(BusinessException.class);

        var users = sql.getMapper(SysUserMapper.class);
        assertThat(users.countDemoMerchant(m)).isEqualTo(1);
        assertThat(users.countDemoMerchant(other)).isZero();
        var sessions = mock(LoginSessionService.class);
        var session = new LoginSessionService.CreatedSession(UUID.randomUUID().toString(), "", "", Instant.now());
        when(sessions.create(any(), any())).thenReturn(session);
        when(sessions.remainingSeconds(session)).thenReturn(7200L);
        try (var validation = Validation.buildDefaultValidatorFactory()) {
            var auth = new AuthService(sql.getMapper(SysUserMapper.class), new BCryptPasswordEncoder(12), sessions,
                    validation.getValidator(), Clock.systemUTC(), new DataSourceTransactionManager(source));
            var user = auth.login(new LoginRequest("demo", password)).user();
            assertThat(user.merchantId()).isEqualTo(String.valueOf(m));
            assertThat(user.role()).isEqualTo("MERCHANT_ADMIN");
        }
    }
}
