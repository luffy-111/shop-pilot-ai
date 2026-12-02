-- Phase 11 Batch 04-C。以 UTC 会话在经批准的目标执行，先核对 V001–V003。
-- MySQL DDL 会隐式提交。执行前应准备备份，失败时先检查对象状态，不盲目重放。

CREATE TABLE session_clarification (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    origin_execution_id BIGINT NOT NULL,
    origin_user_message_id BIGINT NOT NULL,
    asked_by_execution_id BIGINT NOT NULL,
    clarification_message_id BIGINT NOT NULL,
    parent_clarification_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    step_no TINYINT UNSIGNED NOT NULL,
    invalid_answer_count TINYINT UNSIGNED NOT NULL DEFAULT 0,
    missing_slots JSON NOT NULL,
    confirmed_context JSON NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    closed_at DATETIME(3) NULL,
    claimed_by_execution_id BIGINT NULL,
    claimed_at DATETIME(3) NULL,
    consumed_by_execution_id BIGINT NULL,
    consumed_at DATETIME(3) NULL,
    close_reason VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NULL,
    active_conversation_id BIGINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('OPEN', 'CLAIMED') THEN conversation_id ELSE NULL END
    ) STORED,
    PRIMARY KEY (id),
    UNIQUE KEY uk_clarification_scope (merchant_id, user_id, conversation_id, id),
    UNIQUE KEY uk_clarification_active (active_conversation_id),
    UNIQUE KEY uk_clarification_step (origin_execution_id, step_no),
    UNIQUE KEY uk_clarification_successor (parent_clarification_id),
    UNIQUE KEY uk_clarification_message (clarification_message_id),
    UNIQUE KEY uk_clarification_claimant (claimed_by_execution_id),
    UNIQUE KEY uk_clarification_consumer (consumed_by_execution_id),
    KEY idx_clarification_expiry (status, expires_at, id),
    CONSTRAINT fk_clarification_conversation FOREIGN KEY (merchant_id, user_id, conversation_id)
        REFERENCES conversation (merchant_id, user_id, id),
    CONSTRAINT fk_clarification_origin FOREIGN KEY (merchant_id, conversation_id, origin_execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT fk_clarification_asked_by FOREIGN KEY (merchant_id, conversation_id, asked_by_execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT fk_clarification_user_message FOREIGN KEY (origin_user_message_id) REFERENCES chat_message (id),
    CONSTRAINT fk_clarification_assistant FOREIGN KEY (clarification_message_id) REFERENCES chat_message (id),
    CONSTRAINT fk_clarification_parent FOREIGN KEY (merchant_id, user_id, conversation_id, parent_clarification_id)
        REFERENCES session_clarification (merchant_id, user_id, conversation_id, id),
    CONSTRAINT fk_clarification_claimant FOREIGN KEY (merchant_id, conversation_id, claimed_by_execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT fk_clarification_consumer FOREIGN KEY (merchant_id, conversation_id, consumed_by_execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT ck_clarification_version CHECK (version >= 1 AND invalid_answer_count <= 2),
    CONSTRAINT ck_clarification_step CHECK (
        (step_no = 1 AND parent_clarification_id IS NULL AND asked_by_execution_id = origin_execution_id)
        OR (step_no = 2 AND parent_clarification_id IS NOT NULL AND parent_clarification_id <> id
            AND asked_by_execution_id <> origin_execution_id)
    ),
    CONSTRAINT ck_clarification_json CHECK (
        JSON_TYPE(missing_slots) = 'ARRAY' AND JSON_LENGTH(missing_slots) BETWEEN 1 AND 2
        AND JSON_CONTAINS(JSON_ARRAY('METRIC', 'TIME_RANGE'), missing_slots)
        AND (JSON_LENGTH(missing_slots) = 1 OR NOT (JSON_EXTRACT(missing_slots, '$[0]') <=> JSON_EXTRACT(missing_slots, '$[1]')))
        AND JSON_TYPE(confirmed_context) = 'OBJECT' AND OCTET_LENGTH(CAST(confirmed_context AS CHAR CHARACTER SET utf8mb4)) <= 4096
    ),
    CONSTRAINT ck_clarification_time CHECK (
        expires_at > created_at AND updated_at >= created_at
        AND (claimed_at IS NULL OR (claimed_at >= created_at AND claimed_at < expires_at AND claimed_at <= updated_at))
        AND (closed_at IS NULL OR (closed_at >= created_at AND closed_at <= updated_at))
    ),
    CONSTRAINT ck_clarification_state CHECK (
        (status = 'OPEN' AND claimed_by_execution_id IS NULL AND claimed_at IS NULL
            AND consumed_by_execution_id IS NULL AND consumed_at IS NULL AND closed_at IS NULL AND close_reason IS NULL)
        OR (status = 'CLAIMED' AND claimed_by_execution_id IS NOT NULL AND claimed_at IS NOT NULL
            AND consumed_by_execution_id IS NULL AND consumed_at IS NULL AND closed_at IS NULL AND close_reason IS NULL)
        OR (status = 'CONSUMED' AND claimed_by_execution_id IS NULL AND claimed_at IS NULL
            AND consumed_by_execution_id IS NOT NULL AND consumed_at IS NOT NULL
            AND consumed_at >= created_at AND closed_at IS NOT NULL AND consumed_at = closed_at AND close_reason IS NOT NULL)
        OR (status IN ('CANCELLED', 'SUPERSEDED', 'EXPIRED') AND claimed_by_execution_id IS NULL AND claimed_at IS NULL
            AND consumed_by_execution_id IS NULL AND consumed_at IS NULL AND closed_at IS NOT NULL AND close_reason IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE execution_turn_binding (
    execution_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    user_message_id BIGINT NOT NULL,
    user_seq BIGINT NOT NULL,
    protocol_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    action VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    turn_time_anchor DATETIME(3) NOT NULL,
    request_fingerprint BINARY(32) NOT NULL,
    history_projection JSON NOT NULL,
    projection_digest BINARY(32) NOT NULL,
    clarification_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    submitted_version BIGINT NULL,
    claim_version BIGINT NULL,
    accepted_relation VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
    history_effect VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NULL,
    topic_root_execution_id BIGINT NULL,
    source_execution_id BIGINT NULL,
    result_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NULL,
    dispatch_capability VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
    dispatch_attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    dispatch_digest BINARY(32) NULL,
    dispatch_authorized_at DATETIME(3) NULL,
    PRIMARY KEY (execution_id),
    UNIQUE KEY uk_turn_binding_owner_execution (merchant_id, user_id, conversation_id, execution_id),
    UNIQUE KEY uk_turn_binding_user_message (user_message_id),
    UNIQUE KEY uk_turn_binding_user_seq (merchant_id, user_id, conversation_id, user_seq),
    UNIQUE KEY uk_turn_binding_dispatch_attempt (dispatch_attempt_id),
    CONSTRAINT fk_turn_binding_conversation FOREIGN KEY (merchant_id, user_id, conversation_id)
        REFERENCES conversation (merchant_id, user_id, id),
    CONSTRAINT fk_turn_binding_execution FOREIGN KEY (merchant_id, conversation_id, execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT fk_turn_binding_topic FOREIGN KEY (merchant_id, conversation_id, topic_root_execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT fk_turn_binding_source FOREIGN KEY (merchant_id, conversation_id, source_execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT fk_turn_binding_user_message FOREIGN KEY (user_message_id) REFERENCES chat_message (id),
    CONSTRAINT fk_turn_binding_clarification FOREIGN KEY (merchant_id, user_id, conversation_id, clarification_id)
        REFERENCES session_clarification (merchant_id, user_id, conversation_id, id),
    CONSTRAINT ck_turn_binding_profile CHECK (protocol_version = 'p11-context-v1' AND user_seq > 0),
    CONSTRAINT ck_turn_binding_projection CHECK (
        JSON_TYPE(history_projection) = 'OBJECT'
        AND OCTET_LENGTH(CAST(history_projection AS CHAR CHARACTER SET utf8mb4)) <= 8192
    ),
    CONSTRAINT ck_turn_binding_action CHECK (
        (action IN ('TURN', 'NEW_TOPIC') AND clarification_id IS NULL AND submitted_version IS NULL AND claim_version IS NULL)
        OR (action = 'ANSWER' AND clarification_id IS NOT NULL AND submitted_version IS NOT NULL
            AND submitted_version >= 1 AND claim_version IS NOT NULL AND claim_version > 1 AND submitted_version = claim_version - 1)
        OR (action = 'ABANDON' AND clarification_id IS NOT NULL AND submitted_version IS NOT NULL
            AND submitted_version >= 1 AND claim_version IS NULL)
    ),
    CONSTRAINT ck_turn_binding_history CHECK (
        (accepted_relation IS NULL AND history_effect IS NULL AND result_kind IS NULL AND source_execution_id IS NULL)
        OR (accepted_relation IS NOT NULL AND accepted_relation IN ('CONTINUE', 'INDEPENDENT', 'AMBIGUOUS')
            AND history_effect IS NOT NULL AND history_effect IN ('BUSINESS_HEAD', 'BARRIER', 'TRANSPARENT_GREETING')
            AND result_kind IS NOT NULL AND result_kind IN ('ANSWER', 'CLARIFICATION', 'CLARIFICATION_RETRY', 'CLARIFICATION_CLOSED', 'FAILURE')
            AND (history_effect <> 'BUSINESS_HEAD' OR (topic_root_execution_id IS NOT NULL AND result_kind = 'ANSWER'))
            AND (history_effect <> 'TRANSPARENT_GREETING'
                OR (accepted_relation = 'INDEPENDENT' AND result_kind = 'ANSWER' AND source_execution_id IS NULL))
            AND (source_execution_id IS NULL OR (accepted_relation = 'CONTINUE' AND source_execution_id <> execution_id)))
    ),
    CONSTRAINT ck_turn_binding_dispatch CHECK (
        (dispatch_capability IS NULL AND dispatch_attempt_id IS NULL AND dispatch_digest IS NULL AND dispatch_authorized_at IS NULL)
        OR (dispatch_capability IS NOT NULL AND dispatch_capability IN ('SALES_SUMMARY', 'KNOWLEDGE')
            AND dispatch_attempt_id IS NOT NULL AND dispatch_digest IS NOT NULL AND dispatch_authorized_at IS NOT NULL
            AND dispatch_authorized_at >= turn_time_anchor
            AND action <> 'ABANDON' AND (action <> 'ANSWER' OR dispatch_capability = 'SALES_SUMMARY'))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE clarification_transition (
    clarification_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    from_version BIGINT NOT NULL,
    to_version BIGINT NOT NULL,
    from_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
    to_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    execution_id BIGINT NULL,
    message_id BIGINT NULL,
    reason VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at DATETIME(3) NOT NULL,
    PRIMARY KEY (clarification_id, to_version),
    KEY idx_clarification_transition_execution (execution_id, clarification_id, to_version),
    CONSTRAINT fk_transition_clarification FOREIGN KEY (merchant_id, user_id, conversation_id, clarification_id)
        REFERENCES session_clarification (merchant_id, user_id, conversation_id, id),
    CONSTRAINT fk_transition_binding FOREIGN KEY (merchant_id, user_id, conversation_id, execution_id)
        REFERENCES execution_turn_binding (merchant_id, user_id, conversation_id, execution_id),
    CONSTRAINT fk_transition_message FOREIGN KEY (message_id) REFERENCES chat_message (id),
    CONSTRAINT ck_transition_version CHECK (to_version >= 1 AND from_version = to_version - 1),
    CONSTRAINT ck_transition_state CHECK (
        (from_version = 0 AND from_status IS NULL AND to_status = 'OPEN' AND execution_id IS NOT NULL AND message_id IS NOT NULL)
        OR (from_version > 0 AND from_status IS NOT NULL AND (
            (from_status = 'OPEN' AND to_status IN ('CLAIMED', 'CANCELLED', 'SUPERSEDED', 'EXPIRED'))
            OR (from_status = 'CLAIMED' AND to_status IN ('OPEN', 'CONSUMED', 'CANCELLED', 'EXPIRED')))
            AND (to_status = 'EXPIRED' OR execution_id IS NOT NULL))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE execution_context_snapshot (
    execution_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    topic_root_execution_id BIGINT NOT NULL,
    source_user_message_id BIGINT NOT NULL,
    source_assistant_message_id BIGINT NOT NULL,
    source_user_seq BIGINT NOT NULL,
    inherited_from_execution_id BIGINT NULL,
    clarification_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    context_schema_version SMALLINT UNSIGNED NOT NULL,
    semantic_contract_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    policy_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approved_context JSON NOT NULL,
    evidence_digest BINARY(32) NOT NULL,
    source_user_digest BINARY(32) NOT NULL,
    source_assistant_digest BINARY(32) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (execution_id),
    UNIQUE KEY uk_context_scope (merchant_id, user_id, conversation_id, execution_id),
    KEY idx_context_history (merchant_id, user_id, conversation_id, topic_root_execution_id, source_user_seq DESC),
    CONSTRAINT fk_context_binding FOREIGN KEY (merchant_id, user_id, conversation_id, execution_id)
        REFERENCES execution_turn_binding (merchant_id, user_id, conversation_id, execution_id),
    CONSTRAINT fk_context_topic FOREIGN KEY (merchant_id, conversation_id, topic_root_execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT fk_context_inherited FOREIGN KEY (merchant_id, user_id, conversation_id, inherited_from_execution_id)
        REFERENCES execution_context_snapshot (merchant_id, user_id, conversation_id, execution_id),
    CONSTRAINT fk_context_clarification FOREIGN KEY (merchant_id, user_id, conversation_id, clarification_id)
        REFERENCES session_clarification (merchant_id, user_id, conversation_id, id),
    CONSTRAINT fk_context_user_message FOREIGN KEY (source_user_message_id) REFERENCES chat_message (id),
    CONSTRAINT fk_context_assistant_message FOREIGN KEY (source_assistant_message_id) REFERENCES chat_message (id),
    CONSTRAINT ck_context_schema CHECK (
        context_schema_version = 1 AND semantic_contract_version = 'p11-context-v1'
        AND OCTET_LENGTH(policy_version) > 0 AND source_user_seq > 0
        AND (inherited_from_execution_id IS NULL OR inherited_from_execution_id <> execution_id)
    ),
    CONSTRAINT ck_context_json CHECK (
        JSON_TYPE(approved_context) = 'OBJECT'
        AND OCTET_LENGTH(CAST(approved_context AS CHAR CHARACTER SET utf8mb4)) <= 4096
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 常规代码只插入快照和审计。数据库拒绝原地改写，保留期清理须走独立审批。
CREATE TRIGGER trg_clarification_transition_immutable BEFORE UPDATE ON clarification_transition
    FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Clarification transition is immutable';
CREATE TRIGGER trg_execution_context_snapshot_immutable BEFORE UPDATE ON execution_context_snapshot
    FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Execution context snapshot is immutable';

ALTER TABLE agent_execution
    DROP CHECK ck_execution_status,
    ADD CONSTRAINT ck_execution_status CHECK (
        status IN ('RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'INTERRUPTED', 'CLARIFY_REQUIRED', 'CLARIFY_CLOSED')
    );
