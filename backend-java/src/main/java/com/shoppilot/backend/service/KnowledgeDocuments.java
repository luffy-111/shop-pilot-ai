package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.KnowledgeIndexClient;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.KnowledgeDocument;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import com.shoppilot.backend.vo.PageView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "knowledge.index.enabled", havingValue = "true")
public class KnowledgeDocuments {
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeIndexGrants grants;
    private final KnowledgeIndexClient indexer;
    private final Clock clock;
    private final Path root;

    public KnowledgeDocuments(KnowledgeDocumentMapper documents, KnowledgeIndexGrants grants, KnowledgeIndexClient indexer,
                              Clock clock, @Value("${knowledge.storage.root:}") String originalRoot) throws IOException {
        this.documents = documents;
        this.grants = grants;
        this.indexer = indexer;
        this.clock = clock;
        if (originalRoot.isBlank()) throw new IllegalArgumentException("缺少知识文档存储根目录");
        this.root = Path.of(originalRoot).toRealPath();
        if (!Files.isDirectory(root) || !Files.isWritable(root)) throw new IllegalArgumentException("知识文档存储不可用");
    }

    public Map<String, Object> upload(ExecutionIdentity identity, MultipartFile file, String requestId) {
        var doc = saveOriginal(identity, file);
        try {
            if (documents.insert(doc) != 1 || doc.id == null) throw new BusinessException(ErrorCode.PERSISTENCE_FAILED);
        } catch (DataAccessException failure) {
            // 提交不确定时不删除可能已有元数据的原文件。
            throw new BusinessException(ErrorCode.PERSISTENCE_FAILED);
        }
        return runIndex(identity, doc, requestId, null);
    }

    public Map<String, Object> retry(ExecutionIdentity identity, long id, long expected, String requestId) {
        var doc = owned(identity.merchantId(), id);
        if (doc.indexAttempt != expected) throw new BusinessException(ErrorCode.INDEX_ATTEMPT_CONFLICT);
        if ("PROCESSING".equals(doc.indexStatus) && !clock.instant().isBefore(doc.indexDeadlineAt)
                && documents.expire(doc.merchantId, id, expected, clock.instant()) == 1) {
            throw new BusinessException(ErrorCode.INDEX_PREVIOUS_ATTEMPT_UNCERTAIN);
        }
        if (!"FAILED".equals(doc.indexStatus)) throw new BusinessException(ErrorCode.DOCUMENT_STATE_CONFLICT);
        if (doc.indexAttempt >= KnowledgeIndexGrants.MAX_ATTEMPT) throw new BusinessException(ErrorCode.INDEX_ATTEMPT_EXHAUSTED);
        if (!doc.storageKey.matches("[0-9a-f]{32}\\.(pdf|md)")
                || !Files.isRegularFile(root.resolve(doc.storageKey), LinkOption.NOFOLLOW_LINKS)) {
            throw new BusinessException(ErrorCode.DOCUMENT_FILE_MISSING);
        }
        grants.requireStopped(doc);
        var now = clock.instant();
        var deadline = now.plusSeconds(120);
        if (documents.retry(doc.merchantId, doc.id, expected, now, deadline) != 1) {
            throw new BusinessException(ErrorCode.INDEX_ATTEMPT_CONFLICT);
        }
        doc.indexAttempt = expected + 1;
        doc.indexStartedAt = now;
        doc.indexDeadlineAt = deadline;
        doc.indexStatus = "PROCESSING";
        return runIndex(identity, doc, requestId, expected);
    }

    private Map<String, Object> runIndex(ExecutionIdentity identity, KnowledgeDocument doc, String requestId, Long cleanup) {
        boolean stopped = cleanup == null;
        String grant = null;
        try {
            grant = grants.issue(identity, doc, requestId, cleanup);
            stopped = false;
            var result = indexer.index(doc, grant, requestId);
            stopped = result.stopped();
            if (result.error() != null) throw new BusinessException(result.error());
            grants.checkIdentity(identity);
            var now = clock.instant();
            if (!now.isBefore(doc.indexDeadlineAt)) throw new BusinessException(ErrorCode.INDEX_TIMEOUT);
            if (documents.ready(doc.merchantId, doc.id, doc.indexAttempt, now, result.count(),
                    grants.collection(), KnowledgeIndexClient.CHUNKING_JSON) != 1) {
                throw new BusinessException(ErrorCode.INDEX_ATTEMPT_CONFLICT);
            }
        } catch (BusinessException failure) {
            var code = failure.getErrorCode();
            try {
                if (documents.fail(doc.merchantId, doc.id, doc.indexAttempt, clock.instant(), code.getCode(),
                        code.getMessage()) != 1) throw new BusinessException(ErrorCode.PERSISTENCE_FAILED);
            } catch (DataAccessException writeFailure) {
                throw new BusinessException(ErrorCode.PERSISTENCE_FAILED);
            }
            if (stopped) grants.recordStopped(doc);
            throw new BusinessException(code, Map.of(
                    "document_id", doc.id.toString(), "index_attempt", doc.indexAttempt, "index_status", "FAILED"));
        } catch (DataAccessException failure) {
            throw new BusinessException(ErrorCode.PERSISTENCE_FAILED);
        } finally {
            if (grant != null) grants.revoke(grant);
        }
        return detail(doc.merchantId, doc.id);
    }

    public Map<String, Object> detail(long merchant, long id) {
        return view(owned(merchant, id));
    }

    public PageView<Map<String, Object>> list(long merchant, int page, int size, String status, String keyword) {
        var total = documents.countOwned(merchant, status, keyword);
        var items = documents.pageOwned(merchant, status, keyword, size, (page - 1L) * size).stream()
                .map(KnowledgeDocuments::view).toList();
        return new PageView<>(items, page, size, Long.toString(total));
    }

    private KnowledgeDocument owned(long merchant, long id) {
        var doc = documents.findOwned(merchant, id);
        if (doc == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        return doc;
    }

    private KnowledgeDocument saveOriginal(ExecutionIdentity identity, MultipartFile file) {
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > 255
                || name.contains("/") || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        boolean pdf = lower.endsWith(".pdf");
        if (!pdf && !lower.endsWith(".md")) throw new BusinessException(ErrorCode.FILE_TYPE_UNSUPPORTED);
        byte[] bytes;
        try (var input = file.getInputStream()) { bytes = input.readNBytes(MAX_BYTES + 1); }
        catch (IOException failure) { throw new BusinessException(ErrorCode.DOCUMENT_INVALID); }
        if (bytes.length > MAX_BYTES) throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
        if (bytes.length == 0) throw new BusinessException(ErrorCode.DOCUMENT_NO_TEXT);
        if (pdf) {
            if (bytes.length < 5 || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) {
                throw new BusinessException(ErrorCode.DOCUMENT_INVALID);
            }
        } else {
            try { StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)); }
            catch (CharacterCodingException failure) { throw new BusinessException(ErrorCode.DOCUMENT_INVALID); }
            for (byte value : bytes) if (value == 0) throw new BusinessException(ErrorCode.DOCUMENT_INVALID);
            if (bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K' && bytes[2] == 3 && bytes[3] == 4) {
                throw new BusinessException(ErrorCode.DOCUMENT_INVALID);
            }
        }
        grants.checkIdentity(identity);
        var doc = new KnowledgeDocument();
        doc.merchantId = identity.merchantId();
        doc.uploadedBy = identity.userId();
        doc.originalFilename = name;
        doc.fileType = pdf ? "PDF" : "MARKDOWN";
        doc.storageKey = UUID.randomUUID().toString().replace("-", "") + (pdf ? ".pdf" : ".md");
        doc.fileSize = bytes.length;
        try {
            doc.contentSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            Files.write(root.resolve(doc.storageKey), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new BusinessException(ErrorCode.PERSISTENCE_FAILED);
        }
        doc.indexStatus = "PROCESSING";
        doc.indexAttempt = 1;
        doc.indexStartedAt = clock.instant();
        doc.indexDeadlineAt = doc.indexStartedAt.plusSeconds(120);
        return doc;
    }

    private static Map<String, Object> view(KnowledgeDocument d) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", d.id.toString());
        data.put("original_filename", d.originalFilename);
        data.put("file_type", d.fileType);
        data.put("file_size", Long.toString(d.fileSize));
        data.put("index_status", d.indexStatus);
        data.put("index_attempt", d.indexAttempt);
        data.put("chunk_count", d.chunkCount);
        data.put("index_started_at", KnowledgeIndexGrants.time(d.indexStartedAt));
        data.put("index_deadline_at", KnowledgeIndexGrants.time(d.indexDeadlineAt));
        data.put("index_finished_at", KnowledgeIndexGrants.time(d.indexFinishedAt));
        data.put("error_code", d.errorCode);
        data.put("error_message", d.errorMessage);
        data.put("created_at", KnowledgeIndexGrants.time(d.createdAt));
        data.put("updated_at", KnowledgeIndexGrants.time(d.updatedAt));
        return data;
    }
}
