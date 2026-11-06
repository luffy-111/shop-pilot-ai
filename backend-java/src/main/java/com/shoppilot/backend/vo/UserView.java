package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.entity.SysUser;

public record UserView(String id, @JsonProperty("merchant_id") String merchantId,
                       String username, @JsonProperty("display_name") String displayName,
                       String role, String status) {
    public static UserView from(SysUser user) {
        return new UserView(user.id().toString(), user.merchantId() == null ? null : user.merchantId().toString(),
                user.username(), user.displayName(), user.role(), user.status());
    }
}
