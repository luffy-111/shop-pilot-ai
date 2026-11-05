package com.shoppilot.backend.common.exception;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.response.FieldViolation;
import com.shoppilot.backend.common.response.ValidationErrorData;
import com.shoppilot.backend.common.web.ApiErrorWriter;
import com.shoppilot.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.util.ReflectionUtils;
import org.springframework.validation.Errors;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ApiErrorWriter errorWriter;

    public GlobalExceptionHandler(ApiErrorWriter errorWriter) {
        this.errorWriter = errorWriter;
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Object> handleBusiness(BusinessException exception,
                                                  HttpServletRequest request,
                                                  HttpServletResponse response) {
        if (!RequestIdFilter.isApiRequest(request)) {
            throw exception;
        }
        if (response.isCommitted()) {
            return null;
        }
        LOG.warn("API failure: code={}, requestId={}", exception.getErrorCode().getCode(),
                RequestIdFilter.getRequestId(request));
        return errorWriter.response(request, exception.getErrorCode(), exception.getMessage(),
                exception.getData(), HttpHeaders.EMPTY);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception exception,
                                                    HttpServletRequest request,
                                                    HttpServletResponse response) throws Exception {
        if (!RequestIdFilter.isApiRequest(request)) {
            throw exception;
        }
        if (response.isCommitted()) {
            return null;
        }
        // 保留定位帧，不记录原始异常 message/请求正文，避免泄露凭据或业务内容。
        LOG.error("Unhandled API failure: requestId={}, type={}, stack={}",
                RequestIdFilter.getRequestId(request), exception.getClass().getName(),
                Arrays.toString(exception.getStackTrace()));
        return errorWriter.response(request, ErrorCode.INTERNAL_ERROR,
                ErrorCode.INTERNAL_ERROR.getMessage(), null, HttpHeaders.EMPTY);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Object> handleInternalConstraint(ConstraintViolationException exception,
                                                            HttpServletRequest request,
                                                            HttpServletResponse response) throws Exception {
        // Controller 输入已由 MVC 两种校验异常处理；其他调用约束失败保守视为内部错误。
        return handleUnexpected(exception, request, response);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException exception,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (!isApplicationApi(request)) {
            return super.handleMethodArgumentNotValid(exception, headers, status, request);
        }
        List<FieldViolation> violations = bindingViolations(exception.getBindingResult(),
                exception.getBindingResult().getTarget());
        return apiError(request, ErrorCode.PARAM_INVALID, validationData(violations), headers);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException exception, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        if (!isApplicationApi(request)) {
            return super.handleHandlerMethodValidationException(exception, headers, status, request);
        }
        if (exception.isForReturnValue()) {
            return apiError(request, ErrorCode.INTERNAL_ERROR, null, headers);
        }
        List<FieldViolation> violations = new ArrayList<>();
        exception.getParameterValidationResults().forEach(result -> {
            if (result instanceof ParameterErrors errors) {
                violations.addAll(bindingViolations(errors, result.getArgument()));
            } else {
                String fieldName = parameterName(result.getMethodParameter());
                result.getResolvableErrors().forEach(error -> violations.add(
                        new FieldViolation(fieldName, safeReason(error.getDefaultMessage()))));
            }
        });
        exception.getCrossParameterValidationResults().forEach(error ->
                violations.add(new FieldViolation("$", safeReason(error.getDefaultMessage()))));
        return apiError(request, ErrorCode.PARAM_INVALID, validationData(violations), headers);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception exception, Object body,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (!isApplicationApi(request)) {
            return super.handleExceptionInternal(exception, body, headers, status, request);
        }
        ErrorCode code = switch (status.value()) {
            case 400 -> ErrorCode.PARAM_INVALID;
            case 404 -> ErrorCode.RESOURCE_NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            case 406 -> ErrorCode.NOT_ACCEPTABLE;
            case 413 -> ErrorCode.FILE_TOO_LARGE;
            case 415 -> ErrorCode.REQUEST_MEDIA_TYPE_UNSUPPORTED;
            case 500 -> ErrorCode.INTERNAL_ERROR;
            default -> null;
        };
        // 未定义的框架状态仍保留 HTTP 语义，不伪造业务码或将所有错误改成 500。
        if (code == null) {
            return super.handleExceptionInternal(exception, body, headers, status, request);
        }
        return apiError(request, code, null, headers);
    }

    private ResponseEntity<Object> apiError(WebRequest request, ErrorCode code, Object data,
                                            HttpHeaders headers) {
        ServletWebRequest servletRequest = (ServletWebRequest) request;
        HttpServletResponse response = servletRequest.getResponse();
        if (response != null && response.isCommitted()) {
            return null;
        }
        return errorWriter.response(servletRequest.getRequest(), code, code.getMessage(), data, headers);
    }

    private boolean isApplicationApi(WebRequest request) {
        return request instanceof ServletWebRequest servletRequest
                && RequestIdFilter.isApiRequest(servletRequest.getRequest());
    }

    private ValidationErrorData validationData(List<FieldViolation> violations) {
        return new ValidationErrorData(violations.stream().distinct()
                .sorted(Comparator.comparing(FieldViolation::field).thenComparing(FieldViolation::reason))
                .toList());
    }

    private List<FieldViolation> bindingViolations(Errors errors, Object target) {
        List<FieldViolation> result = new ArrayList<>();
        errors.getFieldErrors().forEach(error -> result.add(new FieldViolation(
                externalFieldName(target, error.getField()), safeReason(error.getDefaultMessage()))));
        errors.getGlobalErrors().forEach(error ->
                result.add(new FieldViolation("$", safeReason(error.getDefaultMessage()))));
        return result;
    }

    private String parameterName(MethodParameter parameter) {
        RequestParam query = parameter.getParameterAnnotation(RequestParam.class);
        if (query != null) {
            if (!query.name().isEmpty()) return query.name();
            if (!query.value().isEmpty()) return query.value();
        }
        PathVariable path = parameter.getParameterAnnotation(PathVariable.class);
        if (path != null) {
            if (!path.name().isEmpty()) return path.name();
            if (!path.value().isEmpty()) return path.value();
        }
        return parameter.getParameterName() == null ? "$" : parameter.getParameterName();
    }

    /** 将 Java 字段路径转换为显式 JsonProperty 名称，保留列表下标。 */
    private String externalFieldName(Object target, String path) {
        if (target == null) return path;
        ResolvableType type = ResolvableType.forClass(target.getClass());
        List<String> names = new ArrayList<>();
        for (String segment : path.split("\\.")) {
            int bracket = segment.indexOf('[');
            String property = bracket < 0 ? segment : segment.substring(0, bracket);
            String suffix = bracket < 0 ? "" : segment.substring(bracket);
            Class<?> currentClass = type.resolve(Object.class);
            Field field = ReflectionUtils.findField(currentClass, property);
            if (field == null) {
                names.add(segment);
                type = ResolvableType.forClass(Object.class);
                continue;
            }
            JsonProperty annotation = field.getAnnotation(JsonProperty.class);
            names.add((annotation == null || annotation.value().isEmpty() ? property : annotation.value()) + suffix);
            type = ResolvableType.forField(field, type);
            if (bracket >= 0) {
                type = type.isArray() ? type.getComponentType() : type.getGeneric(0);
            }
        }
        return String.join(".", names);
    }

    private String safeReason(String message) {
        return message == null ? "参数不合法" : message;
    }
}
