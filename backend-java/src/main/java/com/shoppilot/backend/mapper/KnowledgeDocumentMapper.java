package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.KnowledgeDocument;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;

@Mapper
public interface KnowledgeDocumentMapper {
    String COLUMNS = """
            id, merchant_id, uploaded_by, original_filename, file_type, storage_key, file_size, content_sha256,
            index_status, index_attempt, index_started_at, index_deadline_at, index_finished_at, chunk_count,
            error_code, error_message, created_at, updated_at
            """;
    String OWNED = " FROM knowledge_document WHERE merchant_id = #{merchantId} AND id = #{documentId}";
    String FILTERS = """
            FROM knowledge_document WHERE merchant_id = #{merchantId}
            <if test="status != null"> AND index_status = #{status} </if>
            <if test="keyword != null"> AND LOCATE(#{keyword}, original_filename) &gt; 0 </if>
            """;

    @Options(timeout = 5, useGeneratedKeys = true, keyProperty = "id")
    @Insert("""
            INSERT INTO knowledge_document (merchant_id, uploaded_by, original_filename, file_type, storage_key,
                file_size, content_sha256, index_status, index_attempt, index_started_at, index_deadline_at)
            VALUES (#{merchantId}, #{uploadedBy}, #{originalFilename}, #{fileType}, #{storageKey},
                #{fileSize}, #{contentSha256}, 'PROCESSING', 1, #{indexStartedAt}, #{indexDeadlineAt})
            """)
    int insert(KnowledgeDocument document);

    @Options(timeout = 5)
    @Select("SELECT " + COLUMNS + OWNED)
    KnowledgeDocument findOwned(long merchantId, long documentId);

    record ReadyEvidence(long documentId, long merchantId, String originalFilename, long indexAttempt, long chunkCount,
                         String embeddingProvider, String embeddingModel, int embeddingDimension, String collection,
                         String indexConfigId) { }

    String READY_EVIDENCE = """
            SELECT id AS document_id, merchant_id, original_filename, index_attempt, chunk_count,
                   embedding_provider, embedding_model, embedding_dimension, milvus_collection AS collection,
                   CASE WHEN JSON_TYPE(JSON_EXTRACT(chunking_config, '$.index_config_id')) = 'STRING'
                        THEN JSON_UNQUOTE(JSON_EXTRACT(chunking_config, '$.index_config_id')) END AS index_config_id
            FROM knowledge_document
            WHERE merchant_id = #{merchantId} AND index_status = 'READY' AND id IN
            <foreach collection="documentIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            """;
    @Options(timeout = 5)
    @Select("<script> " + READY_EVIDENCE + " </script>")
    List<ReadyEvidence> findReadyEvidence(long merchantId, List<Long> documentIds);

    @Options(timeout = 5)
    @Select("<script> " + READY_EVIDENCE + " ORDER BY id FOR UPDATE </script>")
    List<ReadyEvidence> lockReadyEvidence(long merchantId, List<Long> documentIds);

    @Options(timeout = 5)
    @Select("<script> SELECT COUNT(*) " + FILTERS + "</script>")
    long countOwned(long merchantId, String status, String keyword);

    @Options(timeout = 5)
    @Select("<script> SELECT " + COLUMNS + FILTERS
            + " ORDER BY created_at DESC, id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<KnowledgeDocument> pageOwned(long merchantId, String status, String keyword, int limit, long offset);

    @Options(timeout = 5)
    @Update("""
            UPDATE knowledge_document SET index_status = 'PROCESSING', index_attempt = index_attempt + 1,
                index_started_at = #{now}, index_deadline_at = #{deadline}, index_finished_at = NULL,
                chunk_count = NULL, error_code = NULL, error_message = NULL
            WHERE merchant_id = #{merchantId} AND id = #{documentId} AND index_attempt = #{expected}
                AND index_status = 'FAILED' AND index_attempt < 4294967295
            """)
    int retry(long merchantId, long documentId, long expected, Instant now, Instant deadline);

    @Options(timeout = 5)
    @Update("""
            UPDATE knowledge_document SET index_status = 'READY', index_finished_at = #{now}, chunk_count = #{count},
                embedding_provider = 'qwen', embedding_model = 'text-embedding-v4', embedding_dimension = 1024,
                milvus_collection = #{collection}, chunking_config = #{chunking}
            WHERE merchant_id = #{merchantId} AND id = #{documentId} AND index_attempt = #{attempt}
                AND index_status = 'PROCESSING' AND index_deadline_at > #{now} AND index_started_at <= #{now}
            """)
    int ready(long merchantId, long documentId, long attempt, Instant now, int count, String collection, String chunking);

    @Options(timeout = 5)
    @Update("""
            UPDATE knowledge_document SET index_status = 'FAILED', index_finished_at = GREATEST(index_started_at, #{now}),
                error_code = #{code}, error_message = #{message}, chunk_count = NULL
            WHERE merchant_id = #{merchantId} AND id = #{documentId} AND index_attempt = #{attempt}
                AND index_status = 'PROCESSING'
            """)
    int fail(long merchantId, long documentId, long attempt, Instant now, String code, String message);

    @Options(timeout = 5)
    @Update("""
            UPDATE knowledge_document SET index_status = 'FAILED', index_finished_at = #{now},
                error_code = 'INDEX_TIMEOUT', error_message = '文档索引超时'
            WHERE merchant_id = #{merchantId} AND id = #{documentId} AND index_attempt = #{attempt}
                AND index_status = 'PROCESSING' AND index_deadline_at <= #{now}
            """)
    int expire(long merchantId, long documentId, long attempt, Instant now);
}
