package com.shoppilot.bootstrap;

/**
 * 生产双管理员初始化成功后的脱敏结果；仅在数据库事务确认提交后返回，不包含任何密码或密码哈希。
 */
public record BootstrapResult(
        Long merchantId,
        String merchantCode,
        String merchantName,
        String merchantStatus,
        Long merchantAdminUserId,
        String merchantAdminUsername,
        String merchantAdminDisplayName,
        String merchantAdminRole,
        String merchantAdminStatus,
        Long systemAdminUserId,
        String systemAdminUsername,
        String systemAdminDisplayName,
        String systemAdminRole,
        String systemAdminStatus
) {
}
