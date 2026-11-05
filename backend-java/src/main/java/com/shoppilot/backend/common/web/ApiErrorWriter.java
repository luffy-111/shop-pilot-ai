package com.shoppilot.backend.common.web;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** MVC 和 Filter 共用的错误格式；已提交的流/文件不再写入 JSON。 */
@Component
public class ApiErrorWriter {
    private final JsonMapper jsonMapper;

    public ApiErrorWriter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public ResponseEntity<Object> response(HttpServletRequest request, ErrorCode code,
                                          String message, Object data, HttpHeaders originalHeaders) {
        String requestId = RequestIdFilter.getRequestId(request);
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(originalHeaders);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(RequestIdFilter.HEADER_NAME, requestId);
        addAuthenticationChallenge(headers, code);
        return new ResponseEntity<>(ApiResponse.failure(code, message, data, requestId), headers, code.getStatus());
    }

    public boolean write(HttpServletRequest request, HttpServletResponse response,
                         ErrorCode code, Object data) throws IOException {
        if (response.isCommitted()) {
            return false;
        }
        ResponseEntity<Object> error = response(request, code, code.getMessage(), data, HttpHeaders.EMPTY);
        response.setStatus(error.getStatusCode().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        error.getHeaders().forEach((name, values) -> {
            response.setHeader(name, values.get(0));
            values.stream().skip(1).forEach(value -> response.addHeader(name, value));
        });
        jsonMapper.writeValue(response.getOutputStream(), error.getBody());
        return true;
    }

    private void addAuthenticationChallenge(HttpHeaders headers, ErrorCode code) {
        if (code == ErrorCode.SERVICE_AUTH_FAILED) {
            headers.set(HttpHeaders.WWW_AUTHENTICATE, "ServiceKey realm=\"internal\"");
        } else if (code.getStatus().value() == 401) {
            headers.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
    }
}
