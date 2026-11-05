package com.shoppilot.backend.common.web;

import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestIdFilterTests {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final ApiErrorWriter writer = new ApiErrorWriter(mapper);
    private final RequestIdFilter filter = new RequestIdFilter(writer);

    @AfterEach
    void clearMdc() {
        MDC.remove(RequestIdFilter.MDC_KEY);
    }

    @Test
    void generatedIdIsSharedByRequestResponseAndMdc() throws Exception {
        MockHttpServletRequest request = request("/api/v1/test");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            String id = RequestIdFilter.getRequestId(request);
            assertThat(UUID.fromString(id).toString()).isEqualTo(id);
            assertThat(response.getHeader(RequestIdFilter.HEADER_NAME)).isEqualTo(id);
            assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isEqualTo(id);
        });
        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void untrustedExternalOrInternalHeadersNeverReplaceServerId() throws Exception {
        for (String path : new String[]{"/api/v1/test", "/internal/v1/test"}) {
            MockHttpServletRequest request = request(path);
            String untrusted = UUID.randomUUID().toString();
            request.addHeader(RequestIdFilter.HEADER_NAME, untrusted);
            request.addHeader("X-Service-Key", "unverified-example");
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> { });
            assertThat(response.getHeader(RequestIdFilter.HEADER_NAME)).isNotEqualTo(untrusted);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "not-a-uuid", "1-1-1-1-1", "d6f1ea00-8444-4d4b-9ad6-117450154aa1-extra"})
    void invalidHeadersReturn400WithFreshId(String value) throws Exception {
        MockHttpServletRequest request = request("/api/v1/test");
        request.addHeader(RequestIdFilter.HEADER_NAME, value);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> invoked.set(true));
        assertThat(invoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(400);
        JsonNode body = mapper.readTree(response.getContentAsByteArray());
        assertThat(body.get("code").asString()).isEqualTo("PARAM_INVALID");
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader(RequestIdFilter.HEADER_NAME));
    }

    @Test
    void duplicateHeadersAreRejected() throws Exception {
        MockHttpServletRequest request = request("/api/v1/test");
        request.addHeader(RequestIdFilter.HEADER_NAME, UUID.randomUUID().toString());
        request.addHeader(RequestIdFilter.HEADER_NAME, UUID.randomUUID().toString());
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> { throw new AssertionError("不能继续请求"); });
        assertThat(response.getStatus()).isEqualTo(400);
    }

    @Test
    void verifiedInternalIdCanBeUsedForOutgoingPythonRequest() throws Exception {
        MockHttpServletRequest request = request("/internal/v1/test");
        MockHttpServletResponse response = new MockHttpServletResponse();
        String originalId = UUID.randomUUID().toString();
        filter.doFilter(request, response, (req, res) -> {
            // 模拟未来认证层已核验的上下文；不进行任何 Redis/网络访问。
            RequestIdFilter.adoptVerifiedInternalRequestId(request, response, originalId);
            HttpRequest outgoing = HttpRequest.newBuilder(URI.create("http://agent-python/internal/v1/agent/stream"))
                    .header(RequestIdFilter.HEADER_NAME, RequestIdFilter.getRequestId(request)).build();
            assertThat(outgoing.headers().firstValue(RequestIdFilter.HEADER_NAME)).contains(originalId);
            assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isEqualTo(originalId);
        });
        assertThat(response.getHeader(RequestIdFilter.HEADER_NAME)).isEqualTo(originalId);
        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void publicRequestCannotAdoptAnInternalId() {
        assertThatThrownBy(() -> RequestIdFilter.adoptVerifiedInternalRequestId(request("/api/v1/test"),
                new MockHttpServletResponse(), UUID.randomUUID().toString())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void actuatorBypassesHeaderValidationAndWrapping() throws Exception {
        MockHttpServletRequest request = request("/actuator/health");
        request.addHeader(RequestIdFilter.HEADER_NAME, "invalid");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> invoked.set(true));
        assertThat(invoked).isTrue();
        assertThat(response.getHeader(RequestIdFilter.HEADER_NAME)).isNull();
    }

    @Test
    void previousMdcValueIsRestored() throws Exception {
        MDC.put(RequestIdFilter.MDC_KEY, "outer-context");
        filter.doFilter(request("/api/v1/test"), new MockHttpServletResponse(), (req, res) -> { });
        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isEqualTo("outer-context");
    }

    @Test
    void committedStreamsAreNeverReplacedWithJson() throws Exception {
        for (String contentType : new String[]{"text/event-stream", "application/octet-stream"}) {
            MockHttpServletRequest request = request("/api/v1/test");
            MockHttpServletResponse response = new MockHttpServletResponse();
            response.setContentType(contentType);
            response.getWriter().write("original-content");
            response.flushBuffer();
            assertThat(writer.write(request, response, ErrorCode.INTERNAL_ERROR, null)).isFalse();
            assertThat(response.getContentAsString()).isEqualTo("original-content");
            assertThat(response.getContentType()).startsWith(contentType);
            assertThat(response.getStatus()).isEqualTo(200);
        }
    }

    @Test
    void writerKeepsNullDataAndAuthenticationChallenge() throws Exception {
        MockHttpServletRequest request = request("/internal/v1/test");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(writer.write(request, response, ErrorCode.SERVICE_AUTH_FAILED, null)).isTrue();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("ServiceKey realm=\"internal\"");
        JsonNode body = mapper.readTree(response.getContentAsByteArray());
        assertThat(body.has("data")).isTrue();
        assertThat(body.get("data").isNull()).isTrue();
    }

    private MockHttpServletRequest request(String path) {
        return new MockHttpServletRequest("GET", path);
    }
}
