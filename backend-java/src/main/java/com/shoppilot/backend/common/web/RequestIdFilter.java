package com.shoppilot.backend.common.web;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.FieldViolation;
import com.shoppilot.backend.common.response.ValidationErrorData;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {
    public static final String HEADER_NAME = "X-Request-ID";
    public static final String REQUEST_ID_ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";
    public static final String MDC_KEY = "requestId";
    private static final Pattern UUID_FORMAT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final ApiErrorWriter errorWriter;

    public RequestIdFilter(ApiErrorWriter errorWriter) {
        this.errorWriter = errorWriter;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isApiRequest(request);
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String previousId = MDC.get(MDC_KEY);
        String requestId = getRequestId(request);
        response.setHeader(HEADER_NAME, requestId);
        MDC.put(MDC_KEY, requestId);
        try {
            List<String> suppliedIds = Collections.list(request.getHeaders(HEADER_NAME));
            if (suppliedIds.size() > 1 || (suppliedIds.size() == 1 && !isValid(suppliedIds.get(0)))) {
                errorWriter.write(request, response, ErrorCode.PARAM_INVALID,
                        new ValidationErrorData(List.of(new FieldViolation(HEADER_NAME,
                                "必须提供单个、36字符的标准UUID"))));
                return;
            }
            // 外部值即使合法也不覆盖 Java 生成的 ID，避免伪造/重复执行追踪标识。
            filterChain.doFilter(request, response);
        } finally {
            if (previousId == null) {
                MDC.remove(MDC_KEY);
            } else {
                MDC.put(MDC_KEY, previousId);
            }
        }
    }

    public static String getRequestId(HttpServletRequest request) {
        Object existingId = request.getAttribute(REQUEST_ID_ATTRIBUTE);
        if (existingId instanceof String value && isValid(value)) {
            return value;
        }
        String generatedId = UUID.randomUUID().toString();
        request.setAttribute(REQUEST_ID_ATTRIBUTE, generatedId);
        return generatedId;
    }

    /**
     * 仅供未来内部认证层在服务凭据和执行授权绑定均已验证后调用。
     * 此方法本身不认证；Filter 不会因存在服务头或 /internal 路径就调用它。
     * Java→Python 使用 getRequestId(request) 的返回值设置同名请求头。
     */
    public static void adoptVerifiedInternalRequestId(HttpServletRequest request,
                                                      HttpServletResponse response, String requestId) {
        String path = applicationPath(request);
        if (!(path.equals("/internal/v1") || path.startsWith("/internal/v1/")) || !isValid(requestId)) {
            throw new IllegalArgumentException("需要内部请求和已验证的标准UUID");
        }
        if (response.isCommitted()) {
            throw new IllegalStateException("响应提交后不能替换请求ID");
        }
        String canonicalId = UUID.fromString(requestId).toString();
        request.setAttribute(REQUEST_ID_ATTRIBUTE, canonicalId);
        response.setHeader(HEADER_NAME, canonicalId);
        MDC.put(MDC_KEY, canonicalId);
    }

    public static boolean isApiRequest(HttpServletRequest request) {
        String path = applicationPath(request);
        return path.equals("/api/v1") || path.startsWith("/api/v1/")
                || path.equals("/api/v2") || path.startsWith("/api/v2/")
                || path.equals("/internal/v1") || path.startsWith("/internal/v1/");
    }

    private static String applicationPath(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    private static boolean isValid(String value) {
        return value != null && value.length() == 36 && UUID_FORMAT.matcher(value).matches();
    }
}
