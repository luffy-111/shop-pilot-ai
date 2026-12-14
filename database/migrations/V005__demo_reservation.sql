-- 只记录演示账号的保守预留，与执行同事务提交，失败或超时不返还。
CREATE TABLE demo_reservation (
    execution_id BIGINT NOT NULL PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    day_cn DATE NOT NULL,
    chat_calls INT NOT NULL,
    tool_calls INT NOT NULL,
    cost_fen BIGINT NOT NULL,
    KEY ix_demo_day (merchant_id, user_id, day_cn),
    FOREIGN KEY (execution_id) REFERENCES agent_execution (id),
    FOREIGN KEY (merchant_id, user_id) REFERENCES sys_user (merchant_id, id),
    CHECK (chat_calls BETWEEN 1 AND 6 AND tool_calls BETWEEN 1 AND 5 AND cost_fen > 0)
) ENGINE=InnoDB;
