package com.shoppilot.backend.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Clock;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

public record SalesSummaryToolRequest(
        @JsonProperty("tool_call_id") @JsonDeserialize(using = StrictStringDeserializer.class) String toolCallId,
        @JsonProperty("start_time") @JsonDeserialize(using = StrictStringDeserializer.class) String startTime,
        @JsonProperty("end_time") @JsonDeserialize(using = StrictStringDeserializer.class) String endTime,
        @JsonProperty("time_zone") @JsonDeserialize(using = StrictStringDeserializer.class) String timeZone) {
    private static final DateTimeFormatter UTC_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public StatisticsQuery toQuery(Clock clock) {
        if (toolCallId == null || toolCallId.isEmpty() || toolCallId.codePointCount(0, toolCallId.length()) > 64
                || startTime == null || endTime == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        var query = StatisticsQuery.parse(startTime, endTime, timeZone, clock);
        // 内部时间使用毫秒精度 UTC Z，统计区间的业务校验仍复用 V09。
        if (!UTC_MILLIS.format(query.startTime()).equals(startTime) || !UTC_MILLIS.format(query.endTime()).equals(endTime)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return query;
    }
}
