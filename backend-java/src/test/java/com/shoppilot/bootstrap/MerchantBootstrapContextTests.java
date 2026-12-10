package com.shoppilot.bootstrap;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 Bootstrap 独立最小 Spring 上下文在离线单元测试中不启动 Web 服务、Redis、Agent Runtime 或 Recovery。
 */
@ActiveProfiles("unit")
@SpringBootTest(classes = MerchantBootstrapApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class MerchantBootstrapContextTests {

    @Autowired
    ApplicationContext context;

    @Test
    void loadsOnlyMinimalBootstrapBeansWithoutWebRedisOrAgentRuntime() {
        assertThat(context.getBeanNamesForType(MerchantBootstrapService.class)).hasSize(1);
        assertThat(context.getBeanNamesForType(BootstrapLockManager.class)).hasSize(1);
        PasswordEncoder encoder = context.getBean(PasswordEncoder.class);
        assertThat(encoder).isInstanceOf(BCryptPasswordEncoder.class);
        assertThat(encoder.encode("VerifyCost12!Test")).startsWith("$2a$12$");

        assertThat(context.containsBean("authController")).isFalse();
        assertThat(context.containsBean("loginAuthFilter")).isFalse();
        assertThat(context.containsBean("internalServiceAuthFilter")).isFalse();
        assertThat(context.containsBean("agentExecutionRuntime")).isFalse();
        assertThat(context.containsBean("executionRecoveryLifecycle")).isFalse();
        assertThat(context.containsBean("stringRedisTemplate")).isFalse();
        assertThat(context.getEnvironment().getProperty("local.server.port")).isNull();
    }
}
