package com.shoppilot.backend.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "knowledge.retrieval.enabled", havingValue = "true")
public class KnowledgeCandidateEvidence {
    public static final int MAX_CANDIDATES = 50;
    private static final int MAX_CHUNKS = 128;
    private static final UUID POINT_NAMESPACE = UUID.fromString("b3df92ec-1056-41f4-86a1-626fb818935e");

    private final ExecutionGrantService grants;
    private final KnowledgeDocumentMapper documents;
    private final String collection;
    private final String configId;
    private final Set<String> archivedDocuments;

    public KnowledgeCandidateEvidence(ExecutionGrantService grants, KnowledgeDocumentMapper documents,
                                      @Value("${knowledge.index.collection:}") String collection,
                                      @Value("${knowledge.index.config-id:}") String configId,
                                      @Value("${KNOWLEDGE_ARCHIVED_DOCUMENTS:}") String archive) {
        if (!collection.matches("[a-z0-9][a-z0-9_-]{0,62}") || !configId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("知识检索索引配置无效");
        }
        this.grants = grants;
        this.documents = documents;
        this.collection = collection;
        this.configId = configId;
        var archived = new HashSet<String>();
        if (!archive.isEmpty()) {
            for (String pair : archive.split(",", -1)) {
                try {
                    if (!pair.matches("[1-9][0-9]{0,18}:[1-9][0-9]{0,18}")) throw new NumberFormatException();
                    for (String id : pair.split(":")) Long.parseLong(id);
                    if (!archived.add(pair) || archived.size() > 100) throw new NumberFormatException();
                } catch (NumberFormatException failure) {
                    throw new IllegalArgumentException("KNOWLEDGE_ARCHIVED_DOCUMENTS 需要至多 100 个不重复的商家 ID:文档 ID");
                }
            }
        }
        this.archivedDocuments = Set.copyOf(archived);
    }

    public Result validate(String grant, String requestId, List<Candidate> candidates) {
        var execution = grants.verifyKnowledgeCandidates(grant, requestId);
        long merchant = execution.identity().merchantId();
        if (candidates.isEmpty()) return new Result(List.of(), List.of());

        var available = new HashMap<Long, KnowledgeDocumentMapper.ReadyEvidence>();
        var chunks = new HashMap<Long, Set<UUID>>();
        try {
            var requested = candidates.stream().map(Candidate::documentId).distinct().toList();
            for (var row : documents.findReadyEvidence(merchant, requested)) {
                if (row.merchantId() != merchant || !validProfile(row)) continue;
                available.put(row.documentId(), row);
                chunks.put(row.documentId(), expectedChunks(row));
            }
        } catch (DataAccessException failure) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
        // 查询期间失效的执行或登录态不能得到允许列表。
        grants.verifyKnowledgeCandidates(grant, requestId);
        var allowed = new ArrayList<Allowed>();
        var rejected = new ArrayList<Rejected>();
        for (var candidate : candidates) {
            String document = Long.toString(candidate.documentId());
            String chunk = candidate.chunkId().toString();
            var row = available.get(candidate.documentId());
            if (row != null && chunks.get(row.documentId()).contains(candidate.chunkId())) {
                allowed.add(new Allowed(document, chunk, row.originalFilename(), row.indexAttempt(), row.indexConfigId()));
            } else {
                rejected.add(new Rejected(document, chunk, "NOT_AVAILABLE"));
            }
        }
        return new Result(List.copyOf(allowed), List.copyOf(rejected));
    }

    boolean validProfile(KnowledgeDocumentMapper.ReadyEvidence row) {
        return row.documentId() > 0 && !archivedDocuments.contains(row.merchantId() + ":" + row.documentId())
                && row.originalFilename() != null && !row.originalFilename().isBlank()
                && row.indexAttempt() >= 1 && row.indexAttempt() <= KnowledgeIndexGrants.MAX_ATTEMPT
                && row.chunkCount() >= 1 && row.chunkCount() <= MAX_CHUNKS
                && "qwen".equals(row.embeddingProvider()) && "text-embedding-v4".equals(row.embeddingModel())
                && row.embeddingDimension() == 1024 && collection.equals(row.collection()) && configId.equals(row.indexConfigId());
    }

    static Set<UUID> expectedChunks(KnowledgeDocumentMapper.ReadyEvidence row) {
        MessageDigest sha;
        try { sha = MessageDigest.getInstance("SHA-1"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("UUIDv5 requires SHA-1", impossible); }
        byte[] namespace = ByteBuffer.allocate(16).putLong(POINT_NAMESPACE.getMostSignificantBits())
                .putLong(POINT_NAMESPACE.getLeastSignificantBits()).array();
        String prefix = row.merchantId() + "/" + row.merchantId() + "/" + row.documentId() + "/1/"
                + row.indexAttempt() + "/" + row.indexConfigId() + "/";
        var ids = new HashSet<UUID>();
        for (int i = 0; i < row.chunkCount(); i++) {
            sha.update(namespace);
            byte[] hash = sha.digest((prefix + i).getBytes(StandardCharsets.UTF_8));
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
            var value = ByteBuffer.wrap(hash);
            ids.add(new UUID(value.getLong(), value.getLong()));
        }
        return ids;
    }

    public record Candidate(long documentId, UUID chunkId) {
        public static Candidate parse(String documentId, String chunkId) {
            if (!chunkId.matches("[0-9a-f]{8}-[0-9a-f]{4}-5[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
                throw new BusinessException(ErrorCode.PARAM_INVALID);
            }
            return new Candidate(ReadRequest.positiveId(documentId), UUID.fromString(chunkId));
        }
    }

    public record Allowed(@JsonProperty("document_id") String documentId, @JsonProperty("chunk_id") String chunkId,
                          @JsonProperty("original_filename") String originalFilename,
                          @JsonProperty("index_attempt") long indexAttempt, @JsonProperty("index_config_id") String indexConfigId) { }
    public record Rejected(@JsonProperty("document_id") String documentId, @JsonProperty("chunk_id") String chunkId, String reason) { }
    public record Result(List<Allowed> allowed, List<Rejected> rejected) { }
}
