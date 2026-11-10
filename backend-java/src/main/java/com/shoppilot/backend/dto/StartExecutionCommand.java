package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

/** 仅包含提问参数，身份、来源及期限均由服务端决定。 */
public record StartExecutionCommand(Long conversationId, String clientRequestId, String content) {
    public void validate() {
        if (conversationId == null || conversationId <= 0 || clientRequestId == null
                || !clientRequestId.matches("[A-Za-z0-9._:-]{1,64}") || content == null || content.isBlank()
                || content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 16777215) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }

    @Override
    public String toString() { return "StartExecutionCommand[正文已脱敏]"; }
}
