-- 保留 V007 序号和用量范围约束及原索引、外键。
ALTER TABLE agent_model_dispatch
    DROP CHECK ck_model_dispatch_status,
    DROP CHECK ck_model_dispatch_flags_v7,
    ADD CONSTRAINT ck_model_dispatch_status_v8 CHECK (
        dispatch_status IN ('NOT_DISPATCHED', 'DISPATCHED', 'USAGE_VERIFIED', 'BILLING_UNKNOWN', 'SUPPRESSED')
    ),
    ADD CONSTRAINT ck_model_dispatch_flags_v8 CHECK (
        transport_dispatched IN (0, 1)
        AND usage_verified IN (0, 1)
        AND billing_unknown IN (0, 1)
        AND (transport_dispatch_seq IS NULL OR transport_dispatch_seq BETWEEN 0 AND 6)
        AND (prompt_tokens IS NULL OR prompt_tokens >= 0)
        AND (completion_tokens IS NULL OR completion_tokens >= 0)
        AND (
            (dispatch_status = 'NOT_DISPATCHED' AND transport_dispatched = 0 AND transport_dispatch_seq IS NULL AND usage_verified = 0 AND billing_unknown = 0)
            OR (dispatch_status = 'SUPPRESSED' AND transport_dispatched = 0 AND transport_dispatch_seq IS NULL
                AND usage_verified = 0 AND billing_unknown = 0 AND prompt_tokens IS NULL AND completion_tokens IS NULL)
            OR (dispatch_status = 'DISPATCHED' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 0 AND billing_unknown = 0)
            OR (dispatch_status = 'USAGE_VERIFIED' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 1 AND billing_unknown = 0 AND prompt_tokens IS NOT NULL AND completion_tokens IS NOT NULL)
            OR (dispatch_status = 'BILLING_UNKNOWN' AND transport_dispatched = 1 AND transport_dispatch_seq IS NOT NULL AND usage_verified = 0 AND billing_unknown = 1)
        )
    );
