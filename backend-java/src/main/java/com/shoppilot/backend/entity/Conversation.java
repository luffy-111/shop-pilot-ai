package com.shoppilot.backend.entity;

import java.time.Instant;

/** 主键由 MyBatis 回填，时间和消息序号由数据库默认值生成后回读。 */
public class Conversation {
    private Long id;
    private Long merchantId;
    private Long userId;
    private String title;
    private Long nextMessageSeq;
    private Instant createdAt;
    private Instant updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getMerchantId() { return merchantId; }
    public void setMerchantId(Long merchantId) { this.merchantId = merchantId; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public Long getNextMessageSeq() { return nextMessageSeq; }
    public void setNextMessageSeq(Long nextMessageSeq) { this.nextMessageSeq = nextMessageSeq; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
