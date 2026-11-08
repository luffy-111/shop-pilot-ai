package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.dto.StatisticsQuery;

import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

public record StatisticsIntervalView(@JsonProperty("start_time") String startTime,
                                     @JsonProperty("end_time") String endTime,
                                     @JsonProperty("time_zone") String timeZone, String boundary) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static StatisticsIntervalView from(StatisticsQuery query) {
        return new StatisticsIntervalView(UTC.format(query.startTime()), UTC.format(query.endTime()),
                StatisticsQuery.BUSINESS_ZONE.getId(), "[start,end)");
    }
}
