package com.shoppilot.backend.entity;

/**
 * 认证所需的最小用户投影，merchantStatus 来自关联商家，不是新增字段。
 */
public record SysUser(Long id, Long merchantId, String username, String passwordHash,
                      String displayName, String role, String status, String merchantStatus) {
    @Override
    public String toString() {
        return "SysUser[id=" + id + ", merchantId=" + merchantId + ", passwordHash=[已脱敏]]";
    }
}
