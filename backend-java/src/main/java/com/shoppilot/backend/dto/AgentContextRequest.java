package com.shoppilot.backend.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record AgentContextRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class) String purpose,
        @JsonProperty("execution_id") @JsonDeserialize(using = StrictStringDeserializer.class) String executionId,
        @JsonProperty("conversation_id") @JsonDeserialize(using = StrictStringDeserializer.class) String conversationId) {
    public void validatePurpose() {
        if (purpose == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        if (!"CHAT".equals(purpose)) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
    }
}
