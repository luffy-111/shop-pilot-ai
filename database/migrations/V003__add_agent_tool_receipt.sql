-- 独立工具回执。由运维在获批的目标库手工执行，连接会话须为 UTC。
CREATE TABLE agent_tool_receipt (
    id BIGINT NOT NULL AUTO_INCREMENT,
    execution_id BIGINT NOT NULL,
    tool_call_id VARBINARY(256) NOT NULL,
    tool_seq INT NOT NULL,
    tool_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    tool_arguments JSON NOT NULL,
    tool_result JSON NULL,
    tool_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(3) NOT NULL,
    completed_at DATETIME(3) NULL,
    duration_ms BIGINT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_tool_receipt_call (execution_id, tool_call_id),
    UNIQUE KEY uk_tool_receipt_seq (execution_id, tool_seq),
    CONSTRAINT fk_tool_receipt_execution FOREIGN KEY (execution_id) REFERENCES agent_execution (id) ON DELETE RESTRICT,
    CONSTRAINT ck_tool_receipt_seq CHECK (tool_seq BETWEEN 1 AND 5 AND OCTET_LENGTH(tool_call_id) > 0),
    CONSTRAINT ck_tool_receipt_arguments CHECK (JSON_TYPE(tool_arguments) = 'OBJECT'),
    CONSTRAINT ck_tool_receipt_state CHECK (
        (tool_status = 'PENDING' AND tool_result IS NULL AND error_code IS NULL
            AND completed_at IS NULL AND duration_ms IS NULL)
        OR (tool_status IN ('SUCCEEDED', 'FAILED', 'UNKNOWN')
            AND completed_at IS NOT NULL AND completed_at >= created_at AND duration_ms IS NOT NULL AND duration_ms >= 0
            AND ((tool_status = 'SUCCEEDED' AND tool_result IS NOT NULL AND JSON_TYPE(tool_result) = 'OBJECT' AND error_code IS NULL)
                OR (tool_status IN ('FAILED', 'UNKNOWN') AND tool_result IS NULL AND error_code IS NOT NULL)))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
