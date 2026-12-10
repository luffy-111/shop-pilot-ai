package com.shoppilot.bootstrap;

/**
 * 初始化工具专用异常；消息必须脱敏，禁止包含明文密码或密码哈希。
 */
public final class BootstrapException extends RuntimeException {
    private final BootstrapErrorCode errorCode;

    public BootstrapException(BootstrapErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public BootstrapException(BootstrapErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public BootstrapErrorCode errorCode() {
        return errorCode;
    }
}
