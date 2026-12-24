-- 单条 ALTER 原子替换范围检查，沿用 V006 的外键、唯一索引及状态、时间约束。
ALTER TABLE agent_model_dispatch
    DROP CHECK ck_model_dispatch_seq,
    DROP CHECK ck_model_dispatch_stage,
    DROP CHECK ck_model_dispatch_flags,
    ADD CONSTRAINT ck_model_dispatch_stage_seq_v7 CHECK (
        (stage = 'EMBEDDING' AND call_seq = 0
            AND (transport_dispatch_seq IS NULL OR transport_dispatch_seq = 0)
            AND (prompt_tokens IS NULL OR prompt_tokens BETWEEN 0 AND 8192)
            AND (completion_tokens IS NULL OR completion_tokens = 0))
        OR (stage IN ('INTERPRET', 'REVIEW', 'AGENT') AND call_seq BETWEEN 1 AND 6
            AND (transport_dispatch_seq IS NULL OR transport_dispatch_seq BETWEEN 1 AND 6))
    ),
    ADD CONSTRAINT ck_model_dispatch_flags_v7 CHECK (
        transport_dispatched IN (0, 1)
        AND usage_verified IN (0, 1)
        AND billing_unknown IN (0, 1)
        AND (transport_dispatch_seq IS NULL OR transport_dispatch_seq BETWEEN 0 AND 6)
        AND (prompt_tokens IS NULL OR prompt_tokens >= 0)
        AND (completion_tokens IS NULL OR completion_tokens >= 0)
        AND (
            (dispatch_status = 'NOT_DISPATCHED' AND transport_dispatched = 0 AND transport_dispatch_seq IS NULL AND usage_verified = 0 AND billing_unknown = 0)
            OR (dispatch_status = 'DISPATCHED' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 0 AND billing_unknown = 0)
            OR (dispatch_status = 'USAGE_VERIFIED' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 1 AND billing_unknown = 0 AND prompt_tokens IS NOT NULL AND completion_tokens IS NOT NULL)
            OR (dispatch_status = 'BILLING_UNKNOWN' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 0 AND billing_unknown = 1)
        )
    );
