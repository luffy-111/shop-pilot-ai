package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ReadRequest;

public record MessageListQuery(int pageSize, Long beforeSeqNo) {
    public static MessageListQuery parse(String pageSize, String beforeSeqNo) {
        int size = 20;
        if (pageSize != null) {
            try {
                size = Integer.parseInt(pageSize);
            } catch (NumberFormatException exception) {
                throw new BusinessException(ErrorCode.PARAM_INVALID);
            }
            if (size < 1 || size > 100) throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return new MessageListQuery(size, beforeSeqNo == null ? null : ReadRequest.positiveId(beforeSeqNo));
    }

    public int fetchLimit() {
        return pageSize + 1;
    }
}
