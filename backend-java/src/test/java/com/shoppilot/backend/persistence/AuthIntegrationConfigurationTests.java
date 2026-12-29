package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.KnowledgeDocuments;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ActiveProfiles("auth-integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.profiles.active=auth-integration",
        "execution.service.incoming-key=", "execution.service.outgoing-key=",
        "execution.agent.worker-mode=real", "execution.agent.semantic-mode=unified",
        "execution.agent.runtime.enabled=true", "execution.recovery.enabled=true",
        "knowledge.index.enabled=true", "knowledge.retrieval.enabled=true", "knowledge.answer.enabled=true"
})
class AuthIntegrationConfigurationTests {
    @MockitoBean HikariDataSource dataSource;
    @MockitoBean LettuceConnectionFactory redis;
    @Autowired ApplicationContext context;
    @Autowired Environment environment;
    @Autowired InternalServiceAuthenticator authenticator;

    @DynamicPropertySource
    static void authConfiguration(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:disabled:offline-profile-probe");
        AgentToolEvidenceIT.isolateApplication(registry);
    }

    @Test
    void springStartsWithApprovedProfileAndIsolatedAgentConfiguration() throws Exception {
        assertThat(environment.getActiveProfiles()).containsExactly("auth-integration");
        assertThat(environment.getRequiredProperty("spring.datasource.url"))
                .isEqualTo("jdbc:disabled:offline-profile-probe");
        assertThat(environment.getRequiredProperty("spring.data.redis.database", Integer.class)).isEqualTo(15);
        assertThat(environment.getRequiredProperty("execution.agent.worker-mode")).isEqualTo("mock");
        assertThat(environment.getRequiredProperty("execution.agent.semantic-mode")).isEqualTo("rules");
        assertThat(environment.getRequiredProperty("execution.recovery.enabled", Boolean.class)).isFalse();
        assertThat(context.getBeansOfType(AgentExecutionRuntime.class)).isEmpty();
        assertThat(context.getBeansOfType(KnowledgeDocuments.class)).isEmpty();
        verify(dataSource, never()).getConnection();
        verify(redis, never()).getConnection();
    }

    @Test
    void offlineProfileUsesOnlyMockConnections() throws Exception {
        assertThat(context.getBean(javax.sql.DataSource.class)).isSameAs(dataSource);
        assertThat(context.getBean(org.springframework.data.redis.connection.RedisConnectionFactory.class))
                .isSameAs(redis);
        assertThat(org.mockito.Mockito.mockingDetails(dataSource).isMock()).isTrue();
        assertThat(org.mockito.Mockito.mockingDetails(redis).isMock()).isTrue();
        verify(dataSource, never()).getConnection();
        verify(dataSource, never()).getConnection(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        verify(redis, never()).getConnection();
        verify(redis, never()).getReactiveConnection();
    }

    @Test
    void p01RunnerReceivesOnlyIsolatedSettingsAndAuthenticatesInTheCorrectDirection() {
        Path pythonRoot = Path.of("../agent-python").toAbsolutePath().normalize();
        var child = AuthP01HttpIT.p01Runner(pythonRoot, 12345).environment();
        assertThat(child.keySet().stream().map(name -> name.toUpperCase(Locale.ROOT)).toList())
                .allMatch(Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "PYTHONPATH", "PYTHONIOENCODING",
                        "JAVA_INTERNAL_BASE_URL", "J01_WORKER_MODE", "J01_SEMANTIC_MODE",
                        "PYTHON_TO_JAVA_SERVICE_KEY", "JAVA_TO_PYTHON_SERVICE_KEY")::contains);
        assertThat(child.get("JAVA_INTERNAL_BASE_URL")).isEqualTo("http://127.0.0.1:12345");
        assertThat(child.get("J01_WORKER_MODE")).isEqualTo("mock");
        assertThat(child.get("J01_SEMANTIC_MODE")).isEqualTo("rules");

        String incoming = child.get("PYTHON_TO_JAVA_SERVICE_KEY");
        String outgoing = child.get("JAVA_TO_PYTHON_SERVICE_KEY");
        assertThat(authenticator.outgoingCredential().equals(outgoing)).isTrue();
        authenticator.verifyIncoming(incoming);
        assertThatThrownBy(() -> authenticator.verifyIncoming(outgoing))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.SERVICE_AUTH_FAILED));
    }
}
