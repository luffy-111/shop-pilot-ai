package com.shoppilot.backend.common;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.vo.UserView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Import({InfrastructureMvcTests.TestController.class, InfrastructureMvcTests.AuthFixture.class})
class InfrastructureMvcTests {
    private static final String BASE = "/api/v1/__infrastructure-test";
    @Autowired MockMvc mvc;
    @Autowired JsonMapper mapper;
    @MockitoBean LoginAuthenticationService authentication;

    @BeforeEach
    void authenticatedInfrastructureFixture() {
        // 原测试继续验证响应及异常基础设施；认证本身由独立测试覆盖。
        when(authentication.authenticate("A".repeat(43))).thenReturn(new LoginPrincipal(
                new UserView("101", "1", "demo_admin", "测试用户", "MERCHANT_ADMIN", "ACTIVE")));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class AuthFixture {
        @Bean
        MockMvcBuilderCustomizer infrastructureAuthentication() {
            return builder -> builder.defaultRequest(get("/").header("Authorization", "Bearer " + "A".repeat(43)));
        }
    }

    @Test
    void successContainsExactlyFiveFieldsAndMatchingRequestId() throws Exception {
        MvcResult result = mvc.perform(get(BASE + "/success"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.value").value("ready")).andReturn();
        JsonNode body = body(result);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        String requestId = body.get("requestId").asString();
        assertThat(UUID.fromString(requestId).toString()).isEqualTo(requestId);
        assertThat(result.getResponse().getHeader(RequestIdFilter.HEADER_NAME)).isEqualTo(requestId);
        assertThat(body.get("timestamp").asString()).matches(".*\\.[0-9]{3}Z");
    }

    @Test
    void nullDataIsPresent() throws Exception {
        JsonNode response = body(mvc.perform(get(BASE + "/empty")).andExpect(status().isOk()).andReturn());
        assertThat(response.has("data")).isTrue();
        assertThat(response.get("data").isNull()).isTrue();
    }

    @Test
    void nestedNullsAndMixedNumericRepresentationsArePreserved() throws Exception {
        JsonNode data = body(mvc.perform(get(BASE + "/representations")).andExpect(status().isOk()).andReturn()).get("data");
        assertThat(data.get("prompt_tokens").isNull()).isTrue();
        assertThat(data.get("completion_tokens").isNull()).isTrue();
        assertThat(data.get("id").asString()).isEqualTo("9007199254740993");
        assertThat(data.get("amount").asString()).isEqualTo("0.00");
        assertThat(data.get("quantity").isNumber()).isTrue();
        assertThat(data.get("quantity").asLong()).isEqualTo(4294967295L);
    }

    @Test
    void resourceCreationKeepsHttp201() throws Exception {
        mvc.perform(post(BASE + "/created")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"));
    }

    @Test
    void bodyValidationUsesExternalFieldNameAndDoesNotEchoInput() throws Exception {
        mvc.perform(post(BASE + "/validate").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"display_name\":\"\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"))
                .andExpect(jsonPath("$.data.fields[0].field").value("display_name"))
                .andExpect(jsonPath("$.data.fields[0].rejectedValue").doesNotExist());
    }

    @Test
    void nestedValidationUsesExternalFieldPath() throws Exception {
        mvc.perform(post(BASE + "/validate").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"display_name\":\"demo\",\"child\":{\"child_name\":\"\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.fields[0].field").value("child.child_name"));
    }

    @Test
    void queryValidationUsesMvcMethodValidation() throws Exception {
        mvc.perform(get(BASE + "/query").param("page_size", "0"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"))
                .andExpect(jsonPath("$.data.fields[0].field").value("page_size"));
    }

    @Test
    void invalidReturnValueIsServerError() throws Exception {
        mvc.perform(get(BASE + "/invalid-return"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }

    @Test
    void unknownExceptionIsSanitized() throws Exception {
        mvc.perform(get(BASE + "/unexpected"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("sensitive-internal-detail"))));
    }

    @ParameterizedTest
    @EnumSource(value = ErrorCode.class,
            names = {"AUTH_STATE_UNAVAILABLE", "INDEX_CONFIG_UNAVAILABLE", "MILVUS_UNAVAILABLE"})
    void known503CodesAndSafeDetailsArePreserved(ErrorCode code) throws Exception {
        mvc.perform(get(BASE + "/business/" + code.name()))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(code.name()))
                .andExpect(jsonPath("$.data.execution_id").value("801"));
    }

    @Test
    void unknownJsonPropertiesAreRejected() throws Exception {
        mvc.perform(post(BASE + "/validate").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"display_name\":\"demo\",\"merchant_id\":\"2\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    void malformedJsonAndMissingBodyAreRejected() throws Exception {
        mvc.perform(post(BASE + "/validate").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        mvc.perform(post(BASE + "/validate").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    void typeMismatchIsParameterError() throws Exception {
        mvc.perform(get(BASE + "/query").param("page_size", "abc"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    void http405KeepsAllowHeaderAndConfirmedCode() throws Exception {
        mvc.perform(post(BASE + "/success"))
                .andExpect(status().isMethodNotAllowed()).andExpect(header().string(HttpHeaders.ALLOW, containsString("GET")))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    void http406UsesConfirmedCodeAndJsonEnvelope() throws Exception {
        mvc.perform(get(BASE + "/success").accept(MediaType.APPLICATION_XML))
                .andExpect(status().isNotAcceptable()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
    }

    @Test
    void requestContentTypeAndFileFormatUseDifferent415Codes() throws Exception {
        mvc.perform(post(BASE + "/validate").contentType(MediaType.TEXT_PLAIN).content("demo"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("REQUEST_MEDIA_TYPE_UNSUPPORTED"));
        mvc.perform(get(BASE + "/business/FILE_TYPE_UNSUPPORTED"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("FILE_TYPE_UNSUPPORTED"));
    }

    @Test
    void missingResourceUses404Envelope() throws Exception {
        mvc.perform(get(BASE + "/does-not-exist"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void unauthorizedResponseKeepsBearerChallenge() throws Exception {
        mvc.perform(get(BASE + "/business/AUTH_REQUIRED"))
                .andExpect(status().isUnauthorized()).andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
    }

    @Test
    void ssePreflightFailureIsJsonEvenWhenAcceptIsEventStream() throws Exception {
        mvc.perform(get(BASE + "/sse-before").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isServiceUnavailable()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }

    @Test
    void invalidRequestIdBeforeSseUsesJsonError() throws Exception {
        mvc.perform(get(BASE + "/sse").accept(MediaType.TEXT_EVENT_STREAM)
                        .header(RequestIdFilter.HEADER_NAME, "invalid"))
                .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    void sseSuccessRemainsAnEventStream() throws Exception {
        MvcResult result = mvc.perform(get(BASE + "/sse").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("event:status")))
                .andExpect(content().string(not(containsString("\"code\":\"OK\""))));
    }

    @Test
    void fileDownloadIsNotWrapped() throws Exception {
        mvc.perform(get(BASE + "/file")).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(content().bytes("test-file".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void actuatorHealthKeepsItsNativeResponse() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.code").doesNotExist()).andExpect(jsonPath("$.requestId").doesNotExist());
    }

    private JsonNode body(MvcResult result) {
        return mapper.readTree(result.getResponse().getContentAsByteArray());
    }

    // 仅存在于测试源码；不会进入生产 JAR，也不构成项目业务 API。
    @RestController("infrastructureTestController")
    @RequestMapping(BASE)
    static class TestController {
        @GetMapping(value = "/success", produces = MediaType.APPLICATION_JSON_VALUE)
        ApiResponse<Map<String, String>> success(HttpServletRequest request) {
            return ApiResponse.success(Map.of("value", "ready"), RequestIdFilter.getRequestId(request));
        }

        @GetMapping("/empty")
        ApiResponse<Void> empty(HttpServletRequest request) {
            return ApiResponse.success(null, RequestIdFilter.getRequestId(request));
        }

        @GetMapping("/representations")
        ApiResponse<Representations> representations(HttpServletRequest request) {
            return ApiResponse.success(new Representations("9007199254740993", "0.00", null, null, 4294967295L),
                    RequestIdFilter.getRequestId(request));
        }

        @PostMapping("/created")
        ResponseEntity<ApiResponse<Void>> created(HttpServletRequest request) {
            return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(null, RequestIdFilter.getRequestId(request)));
        }

        @PostMapping(value = "/validate", consumes = MediaType.APPLICATION_JSON_VALUE)
        ApiResponse<Void> validate(@Valid @RequestBody Payload payload, HttpServletRequest request) {
            return ApiResponse.success(null, RequestIdFilter.getRequestId(request));
        }

        @GetMapping("/query")
        ApiResponse<Void> query(@RequestParam(name = "page_size") @Min(1) Integer pageSize, HttpServletRequest request) {
            return ApiResponse.success(null, RequestIdFilter.getRequestId(request));
        }

        @GetMapping("/invalid-return")
        @NotBlank
        String invalidReturn() {
            return " ";
        }

        @GetMapping("/unexpected")
        void unexpected() {
            throw new IllegalStateException("sensitive-internal-detail");
        }

        @GetMapping("/business/{code}")
        void business(@PathVariable String code) {
            throw new BusinessException(ErrorCode.valueOf(code), Map.of("execution_id", "801"));
        }

        @GetMapping(value = "/sse-before", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter sseBefore() {
            throw new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE);
        }

        @GetMapping(value = "/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter sse() throws Exception {
            SseEmitter emitter = new SseEmitter(1000L);
            emitter.send(SseEmitter.event().name("status").data(Map.of("stage", "test")));
            emitter.complete();
            return emitter;
        }

        @GetMapping("/file")
        ResponseEntity<byte[]> file() {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body("test-file".getBytes(StandardCharsets.UTF_8));
        }
    }

    record Payload(@JsonProperty("display_name") @NotBlank String displayName, @Valid Child child) { }
    record Child(@JsonProperty("child_name") @NotBlank String childName) { }
    record Representations(String id, String amount, @JsonProperty("prompt_tokens") String promptTokens,
                           @JsonProperty("completion_tokens") String completionTokens, Long quantity) { }
}
