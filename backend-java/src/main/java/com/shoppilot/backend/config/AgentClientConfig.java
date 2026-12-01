package com.shoppilot.backend.config;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.client.AgentStreamErrorReader;
import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Properties;

/** JDK 17 客户端共享连接；重试策略必须在 JVM 启动时设置，不能在此补设系统属性。 */
@Configuration(proxyBeanMethods = false)
public class AgentClientConfig {
    @Bean
    public HttpClient agentHttpClient(@Value("${execution.agent.base-url:}") String baseUrl) {
        origin(baseUrl);
        requireStartupPolicy();
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(ProxySelector.of(null)).build();
    }

    @Bean
    public AgentStreamClient agentStreamClient(HttpClient agentHttpClient, @Value("${execution.agent.base-url:}") String baseUrl,
            InternalServiceAuthenticator authentication, Clock clock, AgentStreamErrorReader errors,
            @Value("${execution.agent.semantic-mode:rules}") String semanticMode,
            @Value("${execution.agent.worker-mode:mock}") String workerMode) {
        String semantic = switch (semanticMode) {
            case "rules" -> null;
            case "llm", "unified" -> {
                if (!"real".equals(workerMode)) throw new IllegalArgumentException("LLM semantic mode requires the real Worker");
                yield "llm".equals(semanticMode) ? AgentStreamClient.SEMANTIC_PROFILE : AgentStreamClient.UNIFIED_PROFILE;
            }
            default -> throw new IllegalArgumentException("Invalid execution.agent.semantic-mode");
        };
        return new AgentStreamClient(agentHttpClient, origin(baseUrl), authentication, clock, errors, semantic);
    }

    public static URI origin(String value) {
        try {
            URI uri = URI.create(value);
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))
                    || uri.getPort() == 0 || uri.getPort() > 65535) throw new IllegalArgumentException();
            return uri;
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("Invalid Python agent origin");
        }
    }

    public static void requireStartupPolicy() {
        String flag = "-Djdk.httpclient.disableRetryConnect=true";
        if (!"17".equals(System.getProperty("java.specification.version"))
                || !"true".equals(System.getProperty("jdk.httpclient.disableRetryConnect"))
                || !ManagementFactory.getRuntimeMXBean().getInputArguments().contains(flag)) {
            throw new IllegalStateException("JDK 17 requires the HTTP retry policy at JVM launch");
        }
        String retry = System.getProperty("jdk.httpclient.enableAllMethodRetry");
        if (retry == null) {
            var properties = new Properties();
            try (var input = Files.newInputStream(Path.of(System.getProperty("java.home"), "conf", "net.properties"))) {
                properties.load(input);
                retry = properties.getProperty("jdk.httpclient.enableAllMethodRetry");
            } catch (IOException exception) {
                throw new IllegalStateException("Cannot verify the HTTP retry policy");
            }
        }
        if (retry != null && (retry.isEmpty() || Boolean.parseBoolean(retry))) {
            throw new IllegalStateException("HTTP method replay must be disabled");
        }
    }
}
