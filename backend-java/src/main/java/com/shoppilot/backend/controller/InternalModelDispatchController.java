package com.shoppilot.backend.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.auth.InternalServiceAuthFilter;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.ModelDispatchGuardService;
import com.shoppilot.backend.service.ModelDispatchGuardService.ClaimView;
import com.shoppilot.backend.service.ModelDispatchGuardService.CompleteView;
import com.shoppilot.backend.service.ModelDispatchGuardService.DispatchView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Collections;

/**
 * 跨 Worker 模型调用防重与派发状态内部接口；复用服务密钥认证与执行 Grant 绑定校验。
 */
@RestController
public class InternalModelDispatchController {
    private final ExecutionGrantService grants;
    private final ModelDispatchGuardService guard;
    private final ObjectReader claimReader;
    private final ObjectReader dispatchReader;
    private final ObjectReader completeReader;

    public InternalModelDispatchController(ExecutionGrantService grants, ModelDispatchGuardService guard, JsonMapper json) {
        this.grants = grants;
        this.guard = guard;
        // 序号 0 有独立语义，禁止字符串或浮点值被隐式转换为整数。
        json = json.rebuild()
                .disable(tools.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .build();
        this.claimReader = strictReader(json, ClaimRequest.class);
        this.dispatchReader = strictReader(json, DispatchRequest.class);
        this.completeReader = strictReader(json, CompleteRequest.class);
    }

    @PostMapping(value = InternalServiceAuthFilter.MODEL_DISPATCH_CLAIM_PATH,
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ClaimView> claim(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireToolAuthentication(request);
        if (request.getQueryString() != null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request, claimReader, ClaimRequest.class);
        var authorized = grants.verifyModelDispatch(rawGrant, requestId);
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = guard.claim(authorized, rawGrant, body.stage(), body.callSeq());
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @PostMapping(value = InternalServiceAuthFilter.MODEL_DISPATCH_DISPATCH_PATH,
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<DispatchView> dispatch(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireToolAuthentication(request);
        if (request.getQueryString() != null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request, dispatchReader, DispatchRequest.class);
        if (body.callSeq() == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        var authorized = grants.verifyModelDispatch(rawGrant, requestId);
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = guard.markDispatched(authorized, rawGrant, body.callSeq(), body.claimToken());
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @PostMapping(value = InternalServiceAuthFilter.MODEL_DISPATCH_COMPLETE_PATH,
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<CompleteView> complete(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireToolAuthentication(request);
        if (request.getQueryString() != null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request, completeReader, CompleteRequest.class);
        if (body.callSeq() == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        var authorized = grants.verifyModelDispatch(rawGrant, requestId);
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = guard.complete(
                authorized, rawGrant, body.callSeq(), body.claimToken(),
                body.dispatchStatus(), body.promptTokens(), body.completionTokens(), body.errorCode()
        );
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    private static ObjectReader strictReader(JsonMapper json, Class<?> type) {
        return json.readerFor(type)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    private static <T> T read(HttpServletRequest request, ObjectReader reader, Class<T> type) throws IOException {
        try {
            T value = reader.readValue(request.getInputStream());
            if (value == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
            return value;
        } catch (JacksonException invalid) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }

    private static String singleHeader(HttpServletRequest request, String name, ErrorCode error) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(error);
        return values.get(0);
    }

    public record ClaimRequest(
            @JsonProperty("stage") String stage,
            @JsonProperty("call_seq") Integer callSeq
    ) { }

    public record DispatchRequest(
            @JsonProperty("call_seq") Integer callSeq,
            @JsonProperty("claim_token") String claimToken
    ) { }

    public record CompleteRequest(
            @JsonProperty("call_seq") Integer callSeq,
            @JsonProperty("claim_token") String claimToken,
            @JsonProperty("dispatch_status") String dispatchStatus,
            @JsonProperty("prompt_tokens") Integer promptTokens,
            @JsonProperty("completion_tokens") Integer completionTokens,
            @JsonProperty("error_code") String errorCode
    ) { }
}
