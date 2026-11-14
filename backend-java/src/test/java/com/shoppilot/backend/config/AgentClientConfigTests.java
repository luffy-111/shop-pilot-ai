package com.shoppilot.backend.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import java.lang.management.ManagementFactory;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class AgentClientConfigTests {
    @ParameterizedTest
    @ValueSource(strings={"", " ", "not-a-url", "ftp://agent.test", "http://u:p@agent.test", "http://agent.test?q=1",
            "http://agent.test#fragment", "http://agent.test/path", "http://agent.test:0", "http://agent.test:70000", "http:///missing"})
    void refusesInvalidOrNonOriginTargetsWithoutEchoingThem(String origin) {
        assertThatThrownBy(()->AgentClientConfig.origin(origin)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid Python agent origin").hasNoCause();
    }

    @Test void usesSharedNativeHttp11WithFrozenPoliciesAndNormalTls() throws Exception {
        HttpClient client=new AgentClientConfig().agentHttpClient("https://agent.test/");
        assertThat(client.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
        assertThat(client.connectTimeout()).contains(Duration.ofSeconds(3));
        assertThat(client.followRedirects()).isEqualTo(HttpClient.Redirect.NEVER);
        assertThat(client.proxy().orElseThrow().select(URI.create("https://agent.test"))).containsExactly(Proxy.NO_PROXY);
        assertThat(client.authenticator()).isEmpty();assertThat(client.cookieHandler()).isEmpty();
        assertThat(client.sslContext()).isSameAs(SSLContext.getDefault());
        assertThat(AgentClientConfig.origin("http://127.0.0.1:8765/")).isEqualTo(URI.create("http://127.0.0.1:8765/"));
    }

    @Test void actualTestJvmReceivedRetryPolicyAtLaunchRatherThanAsMavenUserProperty() {
        assertThat(System.getProperty("java.specification.version")).isEqualTo("17");
        assertThat(System.getProperty("jdk.httpclient.disableRetryConnect")).isEqualTo("true");
        assertThat(ManagementFactory.getRuntimeMXBean().getInputArguments()).contains("-Djdk.httpclient.disableRetryConnect=true");
        assertThatCode(AgentClientConfig::requireStartupPolicy).doesNotThrowAnyException();
    }

    @ParameterizedTest @ValueSource(strings={"missing", "false", "true", "all-method-retry"})
    void verifiesStartupPolicyInIndependentJvms(String mode) throws Exception {
        var command=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","java.exe").toString()));
        if(!mode.equals("missing"))command.add("-Djdk.httpclient.disableRetryConnect="+(mode.equals("false")?"false":"true"));
        if(mode.equals("all-method-retry"))command.add("-Djdk.httpclient.enableAllMethodRetry=true");
        command.addAll(List.of("-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),StartupProbe.class.getName()));
        var builder=new ProcessBuilder(command).redirectErrorStream(true);
        for(String name:List.of("JDK_JAVA_OPTIONS","JAVA_TOOL_OPTIONS","_JAVA_OPTIONS"))builder.environment().remove(name);
        Process process=builder.start();
        try {
            assertThat(process.waitFor(15,TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isEqualTo(mode.equals("true")?0:2);
        } finally {if(process.isAlive()){process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);}}
    }

    public static class StartupProbe {
        public static void main(String[] ignored) {
            try {AgentClientConfig.requireStartupPolicy();}
            catch(IllegalStateException expected){System.exit(2);}
        }
    }
}
