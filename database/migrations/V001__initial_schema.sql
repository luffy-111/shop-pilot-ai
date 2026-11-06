-- ShopPilot AI - V001 initial schema
-- 设计基线：docs/DATABASE.md v0.7；目标版本：MySQL 8.0.46。
-- 目标库：已存在的 shop_pilot 空库；本脚本不创建数据库或修改数据库级配置。
-- 全部表使用 InnoDB、utf8mb4、utf8mb4_0900_ai_ci；标识字段保留文档指定的排序规则。
-- 建表定义原样提取自文档；已有同名表时应报错，结构差异须单独审核。
-- 时间默认值依赖执行会话时区，本脚本不擅自设置时区或金额舍入政策。
-- 退款跨表/累计金额、支付事实保留等业务校验继续由 Java 事务负责。
-- 本轮仅生成文件并做静态检查，未连接数据库或执行 SQL。

USE `shop_pilot`;

-- 所有 DECIMAL(12,2) 金额均为人民币元（CNY）；不支持部分支付或多币种混算。
-- 金额舍入规则仍待确认，本 DDL 不定义输入转换或舍入政策。
CREATE TABLE merchant (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(100) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_merchant_code (merchant_code),
    CONSTRAINT ck_merchant_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE sys_user (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NULL,
    username VARCHAR(32) CHARACTER SET ascii COLLATE ascii_general_ci NOT NULL,
    password_hash VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    role VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'MERCHANT_ADMIN',
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'ACTIVE',
    last_login_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_username (username),
    UNIQUE KEY uk_user_merchant_id (merchant_id, id),
    CONSTRAINT fk_user_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT ck_user_role CHECK (
        (role = 'MERCHANT_ADMIN' AND merchant_id IS NOT NULL)
        OR (role = 'SYSTEM_ADMIN' AND merchant_id IS NULL)
    ),
    CONSTRAINT ck_user_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE product (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    sku VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(128) NOT NULL,
    price DECIMAL(12,2) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'ON_SALE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_product_merchant_id (merchant_id, id),
    UNIQUE KEY uk_product_merchant_sku (merchant_id, sku),
    KEY idx_product_merchant_status (merchant_id, status, id),
    CONSTRAINT fk_product_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT ck_product_price CHECK (price >= 0),
    CONSTRAINT ck_product_status CHECK (status IN ('ON_SALE', 'OFF_SHELF'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE orders (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    order_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'CREATED',
    order_amount DECIMAL(12,2) NOT NULL,
    paid_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00,
    ordered_at DATETIME(3) NOT NULL,
    paid_at DATETIME(3) NULL,
    completed_at DATETIME(3) NULL,
    cancelled_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_orders_merchant_id (merchant_id, id),
    UNIQUE KEY uk_orders_merchant_no (merchant_id, order_no),
    KEY idx_orders_merchant_ordered (merchant_id, ordered_at, id),
    KEY idx_orders_merchant_paid (merchant_id, paid_at, id),
    CONSTRAINT fk_orders_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    -- 保留数值范围及未支付约束，另由 ck_orders_full_payment 落实已确认的全额支付。
    CONSTRAINT ck_orders_amount CHECK (order_amount >= 0 AND paid_amount >= 0 AND paid_amount <= order_amount),
    CONSTRAINT ck_orders_status CHECK (status IN ('CREATED', 'PAID', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT ck_orders_paid_amount CHECK (paid_at IS NOT NULL OR paid_amount = 0),
    CONSTRAINT ck_orders_full_payment CHECK (paid_at IS NULL OR paid_amount = order_amount),
    CONSTRAINT ck_orders_state_times CHECK (
        (status = 'CREATED' AND paid_at IS NULL AND completed_at IS NULL AND cancelled_at IS NULL)
        OR (status = 'PAID' AND paid_at IS NOT NULL AND completed_at IS NULL AND cancelled_at IS NULL)
        OR (status = 'COMPLETED' AND paid_at IS NOT NULL AND completed_at IS NOT NULL AND cancelled_at IS NULL)
        OR (status = 'CANCELLED' AND completed_at IS NULL AND cancelled_at IS NOT NULL)
    ),
    CONSTRAINT ck_orders_time_order CHECK (
        (paid_at IS NULL OR paid_at >= ordered_at)
        AND (completed_at IS NULL OR (paid_at IS NOT NULL AND completed_at >= paid_at))
        AND (cancelled_at IS NULL OR cancelled_at >= ordered_at)
        AND (cancelled_at IS NULL OR paid_at IS NULL OR cancelled_at >= paid_at)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE order_item (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    line_no INT UNSIGNED NOT NULL,
    product_id BIGINT NOT NULL,
    product_name VARCHAR(128) NOT NULL,
    unit_price DECIMAL(12,2) NOT NULL,
    quantity INT UNSIGNED NOT NULL,
    line_amount DECIMAL(12,2) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_item_order_line (merchant_id, order_id, line_no),
    KEY idx_item_merchant_product (merchant_id, product_id),
    CONSTRAINT fk_item_order FOREIGN KEY (merchant_id, order_id) REFERENCES orders (merchant_id, id),
    CONSTRAINT fk_item_product FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT ck_item_quantity CHECK (quantity > 0 AND line_no > 0),
    CONSTRAINT ck_item_amount CHECK (unit_price >= 0 AND line_amount >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE refund (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    refund_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PROCESSING',
    amount DECIMAL(12,2) NOT NULL,
    reason VARCHAR(500) NULL,
    failure_reason VARCHAR(500) NULL,
    requested_at DATETIME(3) NOT NULL,
    succeeded_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_merchant_no (merchant_id, refund_no),
    KEY idx_refund_merchant_order (merchant_id, order_id),
    KEY idx_refund_merchant_success (merchant_id, status, succeeded_at, order_id),
    CONSTRAINT fk_refund_order FOREIGN KEY (merchant_id, order_id) REFERENCES orders (merchant_id, id),
    CONSTRAINT ck_refund_amount CHECK (amount > 0),
    CONSTRAINT ck_refund_status CHECK (status IN ('PROCESSING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT ck_refund_success CHECK (
        (status = 'SUCCEEDED' AND succeeded_at IS NOT NULL)
        OR (status <> 'SUCCEEDED' AND succeeded_at IS NULL)
    ),
    CONSTRAINT ck_refund_time_order CHECK (succeeded_at IS NULL OR succeeded_at >= requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE conversation (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    title VARCHAR(200) NULL,
    next_message_seq BIGINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_conversation_owner_id (merchant_id, user_id, id),
    KEY idx_conversation_owner_updated (merchant_id, user_id, updated_at, id),
    CONSTRAINT fk_conversation_user FOREIGN KEY (merchant_id, user_id) REFERENCES sys_user (merchant_id, id),
    CONSTRAINT ck_conversation_seq CHECK (next_message_seq > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE agent_execution (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    client_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'RUNNING',
    started_at DATETIME(3) NOT NULL,
    deadline_at DATETIME(3) NOT NULL,
    finished_at DATETIME(3) NULL,
    duration_ms BIGINT NULL,
    model_provider VARCHAR(64) NULL,
    model_name VARCHAR(128) NULL,
    prompt_tokens BIGINT NULL,
    completion_tokens BIGINT NULL,
    model_usage JSON NULL,
    tool_calls JSON NULL,
    resolved_context JSON NULL,
    error_code VARCHAR(64) NULL,
    error_message VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_execution_request (request_id),
    UNIQUE KEY uk_execution_client (merchant_id, user_id, conversation_id, client_request_id),
    UNIQUE KEY uk_execution_conversation_id (merchant_id, conversation_id, id),
    KEY idx_execution_conversation_status (merchant_id, conversation_id, status, id),
    KEY idx_execution_deadline (status, deadline_at),
    CONSTRAINT fk_execution_conversation FOREIGN KEY (merchant_id, user_id, conversation_id)
        REFERENCES conversation (merchant_id, user_id, id),
    CONSTRAINT ck_execution_status CHECK (status IN ('RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'INTERRUPTED')),
    CONSTRAINT ck_execution_finished CHECK (
        (status = 'RUNNING' AND finished_at IS NULL)
        OR (status <> 'RUNNING' AND finished_at IS NOT NULL)
    ),
    CONSTRAINT ck_execution_times CHECK (deadline_at > started_at AND (finished_at IS NULL OR finished_at >= started_at)),
    CONSTRAINT ck_execution_nonnegative CHECK (
        (duration_ms IS NULL OR duration_ms >= 0)
        AND (prompt_tokens IS NULL OR prompt_tokens >= 0)
        AND (completion_tokens IS NULL OR completion_tokens >= 0)
    ),
    CONSTRAINT ck_execution_usage CHECK (model_usage IS NULL OR JSON_TYPE(model_usage) = 'ARRAY'),
    CONSTRAINT ck_execution_tools CHECK (tool_calls IS NULL OR JSON_TYPE(tool_calls) = 'ARRAY'),
    CONSTRAINT ck_execution_context CHECK (resolved_context IS NULL OR JSON_TYPE(resolved_context) = 'OBJECT')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE chat_message (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    execution_id BIGINT NOT NULL,
    seq_no BIGINT NOT NULL,
    role VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content MEDIUMTEXT NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'COMPLETE',
    sources JSON NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_message_conversation_seq (merchant_id, conversation_id, seq_no),
    UNIQUE KEY uk_message_execution_role (execution_id, role),
    KEY idx_message_execution (merchant_id, conversation_id, execution_id),
    CONSTRAINT fk_message_execution FOREIGN KEY (merchant_id, conversation_id, execution_id)
        REFERENCES agent_execution (merchant_id, conversation_id, id),
    CONSTRAINT ck_message_seq CHECK (seq_no > 0),
    CONSTRAINT ck_message_role CHECK (role IN ('USER', 'ASSISTANT')),
    CONSTRAINT ck_message_status CHECK (status IN ('COMPLETE', 'PARTIAL')),
    CONSTRAINT ck_message_user CHECK (role <> 'USER' OR (status = 'COMPLETE' AND sources IS NULL)),
    CONSTRAINT ck_message_sources CHECK (sources IS NULL OR JSON_TYPE(sources) = 'ARRAY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE knowledge_document (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    uploaded_by BIGINT NOT NULL,
    original_filename VARCHAR(255) NOT NULL,
    file_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    storage_key VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    file_size BIGINT NOT NULL,
    content_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    index_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PROCESSING',
    index_attempt INT UNSIGNED NOT NULL DEFAULT 1,
    index_started_at DATETIME(3) NOT NULL,
    index_deadline_at DATETIME(3) NOT NULL,
    index_finished_at DATETIME(3) NULL,
    chunk_count INT UNSIGNED NULL,
    embedding_provider VARCHAR(64) NULL,
    embedding_model VARCHAR(128) NULL,
    embedding_dimension INT UNSIGNED NULL,
    milvus_collection VARCHAR(128) NULL,
    chunking_config JSON NULL,
    error_code VARCHAR(64) NULL,
    error_message VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_document_storage (storage_key),
    KEY idx_document_uploader (merchant_id, uploaded_by),
    KEY idx_document_merchant_created (merchant_id, created_at, id),
    KEY idx_document_deadline (index_status, index_deadline_at),
    CONSTRAINT fk_document_user FOREIGN KEY (merchant_id, uploaded_by) REFERENCES sys_user (merchant_id, id),
    CONSTRAINT ck_document_type CHECK (file_type IN ('PDF', 'MARKDOWN')),
    CONSTRAINT ck_document_size CHECK (file_size > 0),
    CONSTRAINT ck_document_status CHECK (index_status IN ('PROCESSING', 'READY', 'FAILED')),
    CONSTRAINT ck_document_attempt CHECK (index_attempt > 0),
    CONSTRAINT ck_document_finished CHECK (
        (index_status = 'PROCESSING' AND index_finished_at IS NULL)
        OR (index_status <> 'PROCESSING' AND index_finished_at IS NOT NULL)
    ),
    CONSTRAINT ck_document_times CHECK (
        index_deadline_at > index_started_at
        AND (index_finished_at IS NULL OR index_finished_at >= index_started_at)
    ),
    CONSTRAINT ck_document_chunk_config CHECK (chunking_config IS NULL OR JSON_TYPE(chunking_config) = 'OBJECT'),
    CONSTRAINT ck_document_ready CHECK (
        index_status <> 'READY' OR (
            chunk_count IS NOT NULL AND chunk_count > 0
            AND embedding_provider IS NOT NULL AND embedding_model IS NOT NULL
            AND embedding_dimension IS NOT NULL AND embedding_dimension > 0
            AND milvus_collection IS NOT NULL AND chunking_config IS NOT NULL
        )
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
