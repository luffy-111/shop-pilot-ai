-- 跨 Worker 模型调用防重与派发审计表。由运维在获批目标库手工执行，连接会话须为 UTC。
-- 逻辑认领成功不等于 HTTP 已派发；HTTP 已派发不等于供应商已受理或已扣款。
CREATE TABLE agent_model_dispatch (
    id BIGINT NOT NULL AUTO_INCREMENT,
    execution_id BIGINT NOT NULL,
    call_seq INT NOT NULL,
    stage VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    claim_token VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    dispatch_status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    transport_dispatched TINYINT(1) NOT NULL DEFAULT 0,
    transport_dispatch_seq INT NULL,
    usage_verified TINYINT(1) NOT NULL DEFAULT 0,
    billing_unknown TINYINT(1) NOT NULL DEFAULT 0,
    prompt_tokens INT NULL,
    completion_tokens INT NULL,
    error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    claimed_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_dispatch_exec_seq (execution_id, call_seq),
    UNIQUE KEY uk_model_dispatch_exec_transport_seq (execution_id, transport_dispatch_seq),
    UNIQUE KEY uk_model_dispatch_token (execution_id, claim_token),
    KEY ix_model_dispatch_exec_status (execution_id, dispatch_status),
    CONSTRAINT fk_model_dispatch_execution FOREIGN KEY (execution_id) REFERENCES agent_execution (id) ON DELETE RESTRICT,
    CONSTRAINT ck_model_dispatch_seq CHECK (call_seq BETWEEN 1 AND 6),
    CONSTRAINT ck_model_dispatch_stage CHECK (stage IN ('INTERPRET', 'REVIEW', 'AGENT')),
    CONSTRAINT ck_model_dispatch_status CHECK (dispatch_status IN ('NOT_DISPATCHED', 'DISPATCHED', 'USAGE_VERIFIED', 'BILLING_UNKNOWN')),
    CONSTRAINT ck_model_dispatch_flags CHECK (
        transport_dispatched IN (0, 1)
        AND usage_verified IN (0, 1)
        AND billing_unknown IN (0, 1)
        AND (transport_dispatch_seq IS NULL OR transport_dispatch_seq BETWEEN 1 AND 6)
        AND (prompt_tokens IS NULL OR prompt_tokens >= 0)
        AND (completion_tokens IS NULL OR completion_tokens >= 0)
        AND (
            (dispatch_status = 'NOT_DISPATCHED' AND transport_dispatched = 0 AND transport_dispatch_seq IS NULL AND usage_verified = 0 AND billing_unknown = 0)
            OR (dispatch_status = 'DISPATCHED' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 0 AND billing_unknown = 0)
            OR (dispatch_status = 'USAGE_VERIFIED' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 1 AND billing_unknown = 0 AND prompt_tokens IS NOT NULL AND completion_tokens IS NOT NULL)
            OR (dispatch_status = 'BILLING_UNKNOWN' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 0 AND billing_unknown = 1)
        )
    ),
    CONSTRAINT ck_model_dispatch_time CHECK (updated_at >= claimed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
