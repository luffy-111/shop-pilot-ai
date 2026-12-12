package com.shoppilot.backend.common.exception;

import org.springframework.http.HttpStatus;

/** 与 API.md 一致的业务码；HTTP 状态与 JSON code 分开传输。 */
public enum ErrorCode {
    PARAM_INVALID(HttpStatus.BAD_REQUEST, "请求参数不合法"),
    CAPABILITY_UNSUPPORTED(HttpStatus.UNPROCESSABLE_CONTENT,
            "当前智能助手暂不支持该请求，目前支持查询指定时间区间的销售额与已支付订单数，以及以「知识库：」开头的门店知识问答。"),
    MISSING_BUSINESS_PARAM(HttpStatus.BAD_REQUEST, "缺少必要的查询条件（如明确时间区间或统计指标），请补充后重试。"),
    AUTH_REQUIRED(HttpStatus.UNAUTHORIZED, "请先登录"),
    LOGIN_FAILED(HttpStatus.UNAUTHORIZED, "账号或密码错误"),
    SERVICE_AUTH_FAILED(HttpStatus.UNAUTHORIZED, "服务身份验证失败"),
    ACCOUNT_DISABLED(HttpStatus.FORBIDDEN, "账号或商家已停用"),
    MERCHANT_SCOPE_REQUIRED(HttpStatus.FORBIDDEN, "当前用户没有商家权限"),
    EXECUTION_GRANT_INVALID(HttpStatus.FORBIDDEN, "执行授权无效或已过期"),
    EXECUTION_SCOPE_DENIED(HttpStatus.FORBIDDEN, "执行授权不允许此操作"),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "资源不存在或不可访问"),
    FILE_NOT_FOUND(HttpStatus.NOT_FOUND, "文件不存在或不可访问"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "请求方法不允许"),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE, "无法满足要求的响应格式"),
    EXECUTION_ALREADY_EXISTS(HttpStatus.CONFLICT, "执行已存在"),
    REQUEST_CONTENT_CONFLICT(HttpStatus.CONFLICT, "请求标识对应的内容不一致"),
    CONVERSATION_BUSY(HttpStatus.CONFLICT, "当前会话已有正在执行的请求"),
    EXECUTION_ALREADY_RUNNING(HttpStatus.CONFLICT, "执行正在运行"),
    INDEX_ALREADY_RUNNING(HttpStatus.CONFLICT, "文档索引正在运行"),
    DOCUMENT_STATE_CONFLICT(HttpStatus.CONFLICT, "文档状态不允许此操作"),
    INDEX_ATTEMPT_CONFLICT(HttpStatus.CONFLICT, "索引尝试号不匹配"),
    INDEX_ATTEMPT_EXHAUSTED(HttpStatus.CONFLICT, "索引尝试号已达上限"),
    INDEX_PREVIOUS_ATTEMPT_UNCERTAIN(HttpStatus.CONFLICT, "尚不能确认旧索引任务已停止"),
    DOCUMENT_FILE_MISSING(HttpStatus.CONFLICT, "文档原文件缺失"),
    STATISTICS_POLICY_UNCONFIRMED(HttpStatus.CONFLICT, "统计政策尚未确认"),
    FILE_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "上传文件超过限制"),
    REQUEST_MEDIA_TYPE_UNSUPPORTED(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "请求 Content-Type 不受支持"),
    FILE_TYPE_UNSUPPORTED(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "上传文件格式不受支持"),
    DOCUMENT_NO_TEXT(HttpStatus.UNPROCESSABLE_CONTENT, "文档没有可提取的有效文本"),
    DOCUMENT_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "文档内容无法处理"),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "服务内部错误"),
    PERSISTENCE_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "结果保存失败"),
    AGENT_EXECUTION_FAILED(HttpStatus.BAD_GATEWAY, "Agent 执行失败"),
    MODEL_CALL_FAILED(HttpStatus.BAD_GATEWAY, "模型调用失败"),
    TOOL_CALL_FAILED(HttpStatus.BAD_GATEWAY, "工具调用失败"),
    UPSTREAM_PROTOCOL_ERROR(HttpStatus.BAD_GATEWAY, "上游响应协议错误"),
    EMBEDDING_FAILED(HttpStatus.BAD_GATEWAY, "文档向量化失败"),
    INDEX_FAILED(HttpStatus.BAD_GATEWAY, "文档索引失败"),
    AGENT_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Agent 服务暂不可用"),
    MODEL_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "模型服务暂不可用"),
    MILVUS_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "知识检索服务暂不可用"),
    AUTH_STATE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "身份认证或执行授权服务暂不可用"),
    DATA_SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "业务数据服务暂不可用"),
    INDEX_CONFIG_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "知识库索引配置暂不可用"),
    AGENT_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "Agent 执行超时"),
    CLARIFICATION_PENDING(HttpStatus.CONFLICT, "当前会话有待处理的澄清，请使用支持澄清的客户端。"),
    CLARIFICATION_CONFLICT(HttpStatus.CONFLICT, "澄清版本已变化或已关闭。"),
    CLARIFICATION_EXPIRED(HttpStatus.CONFLICT, "澄清已过期。"),
    CLIENT_PROTOCOL_UPGRADE_REQUIRED(HttpStatus.CONFLICT, "请使用支持澄清的客户端。"),
    MODEL_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "模型响应超时"),
    TOOL_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "工具调用超时"),
    INDEX_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "文档索引超时");

    private final HttpStatus status;
    private final String message;

    ErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    public String getCode() {
        return name();
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getMessage() {
        return message;
    }
}
