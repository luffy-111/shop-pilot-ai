package com.shoppilot.bootstrap;

/**
 * 生产一次性商家与管理员初始化工具的受控错误码。
 */
public enum BootstrapErrorCode {
    INVALID_ARGUMENT(2),
    VALIDATION_FAILED(2),
    CONCURRENT_BOOTSTRAP_IN_PROGRESS(1),
    LOCK_ERROR(1),
    MERCHANT_ALREADY_EXISTS(1),
    USER_ALREADY_EXISTS(1),
    DUPLICATE_MERCHANT_CODE(1),
    DUPLICATE_USERNAME(1),
    PERSISTENCE_FAILED(1);

    private final int exitCode;

    BootstrapErrorCode(int exitCode) {
        this.exitCode = exitCode;
    }

    public int exitCode() {
        return exitCode;
    }
}
