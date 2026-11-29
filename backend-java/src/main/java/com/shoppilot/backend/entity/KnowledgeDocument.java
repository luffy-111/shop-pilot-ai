package com.shoppilot.backend.entity;

import java.time.Instant;

/** 持久化记录中的原文件定位信息不进入公开视图。 */
public final class KnowledgeDocument {
    public Long id;
    public Long merchantId;
    public Long uploadedBy;
    public String originalFilename;
    public String fileType;
    public String storageKey;
    public long fileSize;
    public String contentSha256;
    public String indexStatus;
    public long indexAttempt;
    public Instant indexStartedAt;
    public Instant indexDeadlineAt;
    public Instant indexFinishedAt;
    public Long chunkCount;
    public String errorCode;
    public String errorMessage;
    public Instant createdAt;
    public Instant updatedAt;
}
