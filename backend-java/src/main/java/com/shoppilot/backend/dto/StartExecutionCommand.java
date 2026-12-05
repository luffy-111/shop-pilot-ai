package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** 仅包含提问参数，身份、来源及期限均由服务端决定。 */
public record StartExecutionCommand(Long conversationId, String clientRequestId, String content, TurnRequest turn) {
    public static final int QUESTION_BYTES_LIMIT = 16 * 1024;

    public StartExecutionCommand(Long conversationId, String clientRequestId, String content) {
        this(conversationId, clientRequestId, content, null);
    }

    public void validate() {
        if (conversationId == null || conversationId <= 0 || clientRequestId == null
                || !clientRequestId.matches("[A-Za-z0-9._:-]{1,64}")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if (turn != null) TurnRequest.requireRequestId(clientRequestId);
        validateQuestion(content);
    }

    /** Start 和请求装配共用原文字节校验，不替换非法代理字符，不修改正文。 */
    public static void validateQuestion(String question) {
        if (question == null || question.isBlank()) throw new BusinessException(ErrorCode.PARAM_INVALID);
        var encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        var result = encoder.encode(CharBuffer.wrap(question), ByteBuffer.allocate(QUESTION_BYTES_LIMIT), true);
        if (result.isError() || result.isOverflow()) throw new BusinessException(ErrorCode.PARAM_INVALID);
    }

    @Override
    public String toString() { return "StartExecutionCommand[正文已脱敏]"; }
}
