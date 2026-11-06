package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.validation.UsernameNormalizer;
import com.shoppilot.backend.common.validation.Utf8ByteLength;
import com.shoppilot.backend.common.web.StrictStringDeserializer;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.annotation.JsonDeserialize;

public record LoginRequest(
        @NotNull(message = "用户名不能为空")
        @Size(min = 4, max = 32, message = "用户名长度必须为 4～32")
        @Pattern(regexp = UsernameNormalizer.PATTERN, message = "用户名格式不合法")
        @JsonDeserialize(using = StrictStringDeserializer.class) String username,
        @NotNull(message = "密码不能为空")
        @Size(min = 1, message = "密码不能为空")
        @Utf8ByteLength
        @JsonDeserialize(using = StrictStringDeserializer.class) String password) {

    @Override
    public String toString() {
        return "LoginRequest[username=" + username + ", password=[已脱敏]]";
    }
}
