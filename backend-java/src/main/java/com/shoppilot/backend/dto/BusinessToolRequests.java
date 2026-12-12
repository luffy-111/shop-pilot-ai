package com.shoppilot.backend.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Batch 02 只读业务工具内部请求契约；严禁接受 merchant_id、user_id 或任意未声明字段。
 */
public final class BusinessToolRequests {
    public static final int DEFAULT_PAGE = 1;
    public static final int MAX_PAGE = 1000;
    public static final int DEFAULT_SIZE = 10;
    public static final int MAX_SIZE = 20;

    private static final Pattern POSITIVE_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern UTC_MILLIS = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
    private static final Set<String> PRODUCT_STATUSES = Set.of("ON_SALE", "OFF_SHELF");
    private static final Set<String> ORDER_STATUSES = Set.of("CREATED", "PAID", "COMPLETED", "CANCELLED");

    private BusinessToolRequests() { }

    public record ListProductsRequest(
            @JsonProperty("tool_call_id") String toolCallId,
            String keyword,
            String status,
            Integer page,
            Integer size
    ) {
        public ValidatedListProducts validate() {
            String callId = requireCallId(toolCallId);
            String cleanKeyword = optionalKeyword(keyword);
            String cleanStatus = optionalEnum(status, PRODUCT_STATUSES);
            int p = boundedInt(page, DEFAULT_PAGE, MAX_PAGE);
            int s = boundedInt(size, DEFAULT_SIZE, MAX_SIZE);
            var query = ProductListQuery.parse(Integer.toString(p), Integer.toString(s), cleanKeyword, null, cleanStatus);
            var canonical = new LinkedHashMap<String, Object>();
            if (cleanKeyword != null) canonical.put("keyword", cleanKeyword);
            if (cleanStatus != null) canonical.put("status", cleanStatus);
            canonical.put("page", p);
            canonical.put("size", s);
            return new ValidatedListProducts(callId, query, canonical);
        }
    }

    public record ValidatedListProducts(String toolCallId, ProductListQuery query, Map<String, Object> canonicalArgs) { }

    public record GetProductDetailRequest(
            @JsonProperty("tool_call_id") String toolCallId,
            @JsonProperty("product_id") String productId,
            String sku
    ) {
        public ValidatedProductDetail validate() {
            String callId = requireCallId(toolCallId);
            boolean hasId = productId != null;
            boolean hasSku = sku != null;
            // product_id 与 sku 必须严格互斥且二选一。
            if (hasId == hasSku) throw new BusinessException(ErrorCode.PARAM_INVALID);
            var canonical = new LinkedHashMap<String, Object>();
            if (hasId) {
                long parsedId = requirePositiveId(productId);
                canonical.put("product_id", Long.toString(parsedId));
                return new ValidatedProductDetail(callId, parsedId, null, canonical);
            }
            String cleanSku = requireAsciiToken(sku, 64);
            canonical.put("sku", cleanSku);
            return new ValidatedProductDetail(callId, null, cleanSku, canonical);
        }
    }

    public record ValidatedProductDetail(String toolCallId, Long productId, String sku, Map<String, Object> canonicalArgs) { }

    public record ListOrdersRequest(
            @JsonProperty("tool_call_id") String toolCallId,
            String status,
            @JsonProperty("start_time") String startTime,
            @JsonProperty("end_time") String endTime,
            @JsonProperty("time_zone") String timeZone,
            Integer page,
            Integer size
    ) {
        public ValidatedListOrders validate() {
            String callId = requireCallId(toolCallId);
            String cleanStatus = optionalEnum(status, ORDER_STATUSES);
            int p = boundedInt(page, DEFAULT_PAGE, MAX_PAGE);
            int s = boundedInt(size, DEFAULT_SIZE, MAX_SIZE);
            boolean hasStart = startTime != null;
            boolean hasEnd = endTime != null;
            if (hasStart != hasEnd) throw new BusinessException(ErrorCode.PARAM_INVALID);
            if (hasStart) {
                if (!UTC_MILLIS.matcher(startTime).matches() || !UTC_MILLIS.matcher(endTime).matches()) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID);
                }
                if (timeZone != null && !"Asia/Shanghai".equals(timeZone)) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID);
                }
            } else if (timeZone != null && !"Asia/Shanghai".equals(timeZone)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID);
            }
            var query = OrderListQuery.parse(Integer.toString(p), Integer.toString(s), null, cleanStatus, startTime, endTime);
            if (query.orderedStart() != null) {
                Duration span = Duration.between(query.orderedStart(), query.orderedEnd());
                if (span.compareTo(Duration.ofDays(366)) > 0
                        || query.orderedStart().isBefore(Instant.parse("1970-01-01T00:00:01.000Z"))
                        || query.orderedEnd().isAfter(Instant.parse("3001-01-19T00:00:00.000Z"))) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID);
                }
            }
            var canonical = new LinkedHashMap<String, Object>();
            if (cleanStatus != null) canonical.put("status", cleanStatus);
            if (hasStart) {
                canonical.put("start_time", startTime);
                canonical.put("end_time", endTime);
                canonical.put("time_zone", "Asia/Shanghai");
            }
            canonical.put("page", p);
            canonical.put("size", s);
            return new ValidatedListOrders(callId, query, canonical);
        }
    }

    public record ValidatedListOrders(String toolCallId, OrderListQuery query, Map<String, Object> canonicalArgs) { }

    public record GetOrderDetailRequest(
            @JsonProperty("tool_call_id") String toolCallId,
            @JsonProperty("order_id") String orderId,
            @JsonProperty("order_no") String orderNo
    ) {
        public ValidatedOrderDetail validate() {
            String callId = requireCallId(toolCallId);
            boolean hasId = orderId != null;
            boolean hasNo = orderNo != null;
            if (hasId == hasNo) throw new BusinessException(ErrorCode.PARAM_INVALID);
            var canonical = new LinkedHashMap<String, Object>();
            if (hasId) {
                long parsedId = requirePositiveId(orderId);
                canonical.put("order_id", Long.toString(parsedId));
                return new ValidatedOrderDetail(callId, parsedId, null, canonical);
            }
            String cleanNo = requireAsciiToken(orderNo, 64);
            canonical.put("order_no", cleanNo);
            return new ValidatedOrderDetail(callId, null, cleanNo, canonical);
        }
    }

    public record ValidatedOrderDetail(String toolCallId, Long orderId, String orderNo, Map<String, Object> canonicalArgs) { }

    private static String requireCallId(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 64 || raw.isBlank()
                || raw.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return raw;
    }

    private static String optionalKeyword(String raw) {
        if (raw == null) return null;
        String trimmed = raw.strip();
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > 64
                || trimmed.codePoints().anyMatch(c -> c < 32 || c == 127)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return trimmed;
    }

    private static String optionalEnum(String raw, Set<String> allowed) {
        if (raw == null) return null;
        if (!allowed.contains(raw)) throw new BusinessException(ErrorCode.PARAM_INVALID);
        return raw;
    }

    private static int boundedInt(Integer raw, int defaultValue, int max) {
        int val = raw == null ? defaultValue : raw;
        if (val < 1 || val > max) throw new BusinessException(ErrorCode.PARAM_INVALID);
        return val;
    }

    private static long requirePositiveId(String raw) {
        if (raw == null || !POSITIVE_ID.matcher(raw).matches()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException invalid) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }

    private static String requireAsciiToken(String raw, int maxLen) {
        if (raw == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String trimmed = raw.strip();
        if (trimmed.isEmpty() || trimmed.length() > maxLen
                || !trimmed.chars().allMatch(c -> c >= 33 && c <= 126)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return trimmed;
    }
}
