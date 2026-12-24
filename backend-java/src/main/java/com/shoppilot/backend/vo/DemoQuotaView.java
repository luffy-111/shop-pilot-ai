package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.service.DemoPolicy;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

/** Demo 每日共享提问额度只读快照视图，不含其他访客或内部计费明细。 */
public record DemoQuotaView(
        @JsonProperty("business_date") String businessDate,
        @JsonProperty("time_zone") String timeZone,
        @JsonProperty("daily_questions_limit") int dailyQuestionsLimit,
        @JsonProperty("used_questions") long usedQuestions,
        @JsonProperty("remaining_questions") int remainingQuestions,
        boolean shared,
        @JsonProperty("snapshot_at") String snapshotAt) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static DemoQuotaView from(DemoPolicy.QuotaSnapshot snapshot, Instant snapshotAt) {
        return new DemoQuotaView(
                snapshot.businessDate().toString(),
                StatisticsQuery.BUSINESS_ZONE.getId(),
                snapshot.dailyQuestionsLimit(),
                snapshot.usedQuestions(),
                snapshot.remainingQuestions(),
                true,
                UTC.format(snapshotAt));
    }
}
