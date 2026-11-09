package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ReadRequest;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record SourceView(@JsonProperty("document_id") String documentId,
                         @JsonProperty("chunk_id") String chunkId,
                         @JsonProperty("original_filename") String originalFilename,
                         Integer page, String heading) {
    public static List<SourceView> readSnapshot(String stored, JsonMapper json) {
        if (stored == null) return null;
        try {
            JsonNode array = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(stored);
            if (array == null || !array.isArray()) throw new IllegalArgumentException();
            var sources = new ArrayList<SourceView>();
            for (JsonNode node : array) {
                if (!node.isObject()) throw new IllegalArgumentException();
                String documentId = requiredText(node, "document_id");
                ReadRequest.positiveId(documentId);
                String chunkId = requiredText(node, "chunk_id");
                String filename = requiredText(node, "original_filename");
                JsonNode rawPage = node.get("page");
                Integer page = null;
                if (rawPage != null && !rawPage.isNull()) {
                    if (!rawPage.isIntegralNumber() || !rawPage.canConvertToInt() || rawPage.asInt() < 1) throw new IllegalArgumentException();
                    page = rawPage.asInt();
                }
                JsonNode rawHeading = node.get("heading");
                if (rawHeading != null && !rawHeading.isNull() && !rawHeading.isString()) throw new IllegalArgumentException();
                String heading = rawHeading == null || rawHeading.isNull() ? null : rawHeading.asString();
                // 只投影公开白名单字段，不返回原始 JSON 或附加内部元数据。
                sources.add(new SourceView(documentId, chunkId, filename, page, heading));
            }
            return List.copyOf(sources);
        } catch (RuntimeException exception) {
            // 已存储数据异常不能变成客户端参数错误，也不能回显来源正文或解析异常。
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString() || value.asString().isEmpty()) throw new IllegalArgumentException();
        return value.asString();
    }
}
