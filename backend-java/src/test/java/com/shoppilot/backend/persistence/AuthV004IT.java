package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 仅对已经批准并应用迁移的隔离库执行验证。 */
class AuthV004IT {
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 11, 6, 0, 0);
    private static final String REQUEST_COUNT = "SELECT COUNT(*) FROM agent_execution WHERE request_id=? AND merchant_id=?";
    private static final List<String> CLEANUP_ORDER = List.of(
            "execution_context_snapshot", "clarification_transition", "execution_turn_binding",
            "session_clarification", "chat_message", "agent_execution", "conversation", "sys_user");

    private static AuthIntegrationTarget target;
    private static V004SchemaContract contract;

    @BeforeAll
    static void verifyApprovedSchemaBeforeAnyFixture() throws Exception {
        contract = V004SchemaContract.load();
        target = new AuthIntegrationTarget();
        try (var connection = target.openDatabase()) {
            var jdbc = jdbc(connection);
            AuthIntegrationTarget.databaseEvidence(jdbc);
            contract.verifyV004(jdbc);
        }
    }

    @Test
    void exposesTheFullV004ContractInMySql() throws Exception {
        try (var connection = target.openDatabase()) {
            var jdbc = jdbc(connection);
            AuthIntegrationTarget.databaseEvidence(jdbc);
            contract.verifyV004(jdbc);
        }
    }

    @Test
    void clarificationTransitionRejectsUpdateAndRetainsOriginalRow() throws Exception {
        try (var fixture = newFixture()) {
            var graph = fixture.graph();
            String original = "SELECT * FROM clarification_transition WHERE clarification_id=? AND to_version=1 AND merchant_id=?";
            var before = fixture.jdbc.queryForMap(original, graph.clarification(), fixture.merchant);
            rejected("45000", 1644, triggerMessage("trg_clarification_transition_immutable"),
                    () -> fixture.jdbc.update("""
                            UPDATE clarification_transition SET reason='UPDATE_ATTEMPT'
                            WHERE clarification_id=? AND to_version=1 AND merchant_id=?
                            """, graph.clarification(), fixture.merchant));
            assertThat(fixture.jdbc.queryForMap(original, graph.clarification(), fixture.merchant))
                    .usingRecursiveComparison().isEqualTo(before);
        }
    }

    @Test
    void executionContextSnapshotRejectsUpdateAndRetainsOriginalRow() throws Exception {
        try (var fixture = newFixture()) {
            var graph = fixture.graph();
            String original = "SELECT * FROM execution_context_snapshot WHERE execution_id=? AND merchant_id=?";
            var before = fixture.jdbc.queryForMap(original, graph.execution(), fixture.merchant);
            rejected("45000", 1644, triggerMessage("trg_execution_context_snapshot_immutable"),
                    () -> fixture.jdbc.update("""
                            UPDATE execution_context_snapshot SET policy_version='UPDATE_ATTEMPT'
                            WHERE execution_id=? AND merchant_id=?
                            """, graph.execution(), fixture.merchant));
            assertThat(fixture.jdbc.queryForMap(original, graph.execution(), fixture.merchant))
                    .usingRecursiveComparison().isEqualTo(before);
        }
    }

    @Test
    void storesEveryDeclaredExecutionStatusAndRejectsUnknownStatusWithoutResidue() throws Exception {
        try (var fixture = newFixture()) {
            for (String status : contract.allowedStatuses()) {
                long id = fixture.execution(fixture.conversation, status, UUID.randomUUID().toString());
                assertThat(fixture.jdbc.queryForObject("""
                        SELECT status FROM agent_execution WHERE id=? AND merchant_id=?
                        """, String.class, id, fixture.merchant)).isEqualTo(status);
            }

            String rejectedRequest = UUID.randomUUID().toString();
            rejected("HY000", 3819, "ck_execution_status",
                    () -> fixture.execution(fixture.conversation, "V004_INVALID", rejectedRequest));
            assertThat(fixture.jdbc.queryForObject(REQUEST_COUNT, Long.class, rejectedRequest, fixture.merchant))
                    .isZero();
            assertThat(fixture.jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_execution WHERE merchant_id=?", Long.class, fixture.merchant))
                    .isEqualTo(contract.allowedStatuses().size());
        }
    }

    @Test
    void storesAnOwnedGraphAndEnforcesScopeUniquenessAndRequiredFields() throws Exception {
        try (var fixture = newFixture()) {
            var graph = fixture.graph();
            assertThat(fixture.jdbc.queryForObject("""
                    SELECT COUNT(*) FROM execution_context_snapshot s
                    JOIN execution_turn_binding b ON b.execution_id=s.execution_id
                         AND b.merchant_id=s.merchant_id AND b.user_id=s.user_id
                         AND b.conversation_id=s.conversation_id
                    JOIN session_clarification c ON c.id=s.clarification_id
                         AND c.merchant_id=s.merchant_id AND c.user_id=s.user_id
                         AND c.conversation_id=s.conversation_id
                    JOIN clarification_transition t ON t.clarification_id=c.id AND t.execution_id=b.execution_id
                         AND t.merchant_id=c.merchant_id AND t.user_id=c.user_id
                         AND t.conversation_id=c.conversation_id AND t.message_id=s.source_assistant_message_id
                    WHERE s.execution_id=? AND s.merchant_id=? AND b.user_message_id=s.source_user_message_id
                      AND c.origin_execution_id=s.topic_root_execution_id
                      AND c.active_conversation_id=c.conversation_id AND c.invalid_answer_count=0
                    """, Long.class, graph.execution(), fixture.merchant)).isEqualTo(1);

            long next = fixture.execution(fixture.conversation, "RUNNING", UUID.randomUUID().toString());
            long nextUser = fixture.message(fixture.conversation, next, 3, "USER");
            long nextAssistant = fixture.message(fixture.conversation, next, 4, "ASSISTANT");
            String duplicate = UUID.randomUUID().toString();
            rejected("23000", 1062, "uk_clarification_active",
                    () -> fixture.openClarification(duplicate, next, nextUser, nextAssistant));
            assertThat(fixture.jdbc.queryForObject(
                    "SELECT COUNT(*) FROM session_clarification WHERE id=? AND merchant_id=?",
                    Long.class, duplicate, fixture.merchant)).isZero();

            long otherConversation = fixture.createConversation();
            rejected("23000", 1452, "fk_turn_binding_execution",
                    () -> fixture.bind(otherConversation, next, nextUser, 3, "p11-context-v1"));
            rejected("23000", 1048, "protocol_version",
                    () -> fixture.bind(fixture.conversation, next, nextUser, 3, null));
            rejected("HY000", 3819, "ck_turn_binding_profile",
                    () -> fixture.bind(fixture.conversation, next, nextUser, 0, "p11-context-v1"));
            assertThat(fixture.jdbc.queryForObject(
                    "SELECT COUNT(*) FROM execution_turn_binding WHERE execution_id=? AND merchant_id=?",
                    Long.class, next, fixture.merchant)).isZero();
        }
    }

    private static String triggerMessage(String name) {
        var body = contract.triggers().get(name).body();
        String quoted = body.get(body.size() - 1);
        return quoted.substring(1, quoted.length() - 1);
    }

    private static void rejected(String state, int code, String diagnostic, Runnable action) {
        var failure = assertThrows(DataAccessException.class, action::run);
        assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class, sql -> {
            assertThat(sql.getSQLState()).isEqualTo(state);
            assertThat(sql.getErrorCode()).isEqualTo(code);
            assertThat(sql.getMessage()).contains(diagnostic);
        });
    }

    private static Fixture newFixture() throws SQLException {
        var connection = target.openDatabase();
        try {
            var jdbc = jdbc(connection);
            AuthIntegrationTarget.databaseEvidence(jdbc);
            connection.setAutoCommit(false);
            return new Fixture(connection, jdbc);
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private static JdbcTemplate jdbc(Connection connection) {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        jdbc.setQueryTimeout(5);
        return jdbc;
    }

    private record Graph(long execution, String clarification) { }

    private static final class Fixture implements AutoCloseable {
        private final Connection connection;
        private final JdbcTemplate jdbc;
        private final String namespace = "v4" + UUID.randomUUID().toString().replace("-", "").substring(0, 30);
        private long merchant;
        private long user;
        private long conversation;

        private Fixture(Connection connection, JdbcTemplate jdbc) {
            this.connection = connection;
            this.jdbc = jdbc;
        }

        private void initializeOwner() {
            if (merchant != 0) {
                return;
            }
            System.out.println("V004 夹具标识：" + namespace);
            merchant = insert("INSERT INTO merchant (merchant_code,name) VALUES (?,?)", namespace, namespace);
            user = insert("""
                    INSERT INTO sys_user (merchant_id,username,password_hash,display_name) VALUES (?,?,?,?)
                    """, merchant, namespace, "v004-fixture-only", namespace);
            conversation = createConversation();
        }

        private long createConversation() {
            return insert("INSERT INTO conversation (merchant_id,user_id) VALUES (?,?)", merchant, user);
        }

        private long execution(long owner, String status, String requestId) {
            initializeOwner();
            long scope = owner == 0 ? conversation : owner;
            return insert("""
                    INSERT INTO agent_execution
                        (merchant_id,user_id,conversation_id,client_request_id,request_id,status,
                         started_at,deadline_at,finished_at)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, merchant, user, scope, requestId, requestId, status,
                    CREATED, CREATED.plusMinutes(1), "RUNNING".equals(status) ? null : CREATED.plusSeconds(1));
        }

        private long message(long owner, long execution, long sequence, String role) {
            return insert("""
                    INSERT INTO chat_message (merchant_id,conversation_id,execution_id,seq_no,role,content)
                    VALUES (?,?,?,?,?,?)
                    """, merchant, owner, execution, sequence, role, namespace);
        }

        private void openClarification(String id, long execution, long question, long answer) {
            jdbc.update("""
                    INSERT INTO session_clarification
                        (id,merchant_id,user_id,conversation_id,origin_execution_id,origin_user_message_id,
                         asked_by_execution_id,clarification_message_id,step_no,missing_slots,confirmed_context,
                         status,version,created_at,updated_at,expires_at)
                    VALUES (?,?,?,?,?,?,?,?,1,'["METRIC"]','{}','OPEN',1,?,?,?)
                    """, id, merchant, user, conversation, execution, question, execution, answer,
                    CREATED, CREATED, CREATED.plusMinutes(10));
        }

        private void bind(long owner, long execution, long question, long sequence, String protocol) {
            jdbc.update("""
                    INSERT INTO execution_turn_binding
                        (execution_id,merchant_id,user_id,conversation_id,user_message_id,user_seq,
                         protocol_version,action,turn_time_anchor,request_fingerprint,history_projection,projection_digest)
                    VALUES (?,?,?,?,?,?,?,'TURN',?,?,'{}',?)
                    """, execution, merchant, user, owner, question, sequence, protocol, CREATED,
                    new byte[32], new byte[32]);
        }

        private Graph graph() {
            long root = execution(0, "CLARIFY_REQUIRED", UUID.randomUUID().toString());
            long question = message(conversation, root, 1, "USER");
            long answer = message(conversation, root, 2, "ASSISTANT");
            String clarification = UUID.randomUUID().toString();

            openClarification(clarification, root, question, answer);
            bind(conversation, root, question, 1, "p11-context-v1");
            jdbc.update("""
                    INSERT INTO clarification_transition
                        (clarification_id,merchant_id,user_id,conversation_id,from_version,to_version,from_status,
                         to_status,execution_id,message_id,reason,occurred_at)
                    VALUES (?,?,?,?,0,1,NULL,'OPEN',?,?,'V004_TEST',?)
                    """, clarification, merchant, user, conversation, root, answer, CREATED);
            jdbc.update("""
                    INSERT INTO execution_context_snapshot
                        (execution_id,merchant_id,user_id,conversation_id,topic_root_execution_id,
                         source_user_message_id,source_assistant_message_id,source_user_seq,clarification_id,
                         context_schema_version,semantic_contract_version,policy_version,approved_context,
                         evidence_digest,source_user_digest,source_assistant_digest,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,1,'p11-context-v1','v004-test','{}',?,?,?,?)
                    """, root, merchant, user, conversation, root, question, answer, 1, clarification,
                    new byte[32], new byte[32], new byte[32], CREATED);
            return new Graph(root, clarification);
        }

        private long insert(String sql, Object... args) {
            var keys = new GeneratedKeyHolder();
            jdbc.update(conn -> {
                var statement = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
                for (int i = 0; i < args.length; i++) {
                    statement.setObject(i + 1, args[i]);
                }
                return statement;
            }, keys);
            return Objects.requireNonNull(keys.getKey()).longValue();
        }

        @Override
        public void close() throws SQLException {
            try (connection) {
                try {
                    removeOwnedRows();
                } finally {
                    connection.rollback();
                    verifyNoResidue();
                }
            } catch (SQLException | RuntimeException | Error failure) {
                failure.addSuppressed(new IllegalStateException(
                        "V004 夹具标识：" + namespace + "，merchant_id=" + merchant + "，user_id=" + user));
                throw failure;
            }
        }

        private void removeOwnedRows() {
            if (merchant == 0) {
                return;
            }
            assertThat(jdbc.queryForObject("SELECT merchant_code FROM merchant WHERE id=?", String.class, merchant))
                    .isEqualTo(namespace);
            // 这些表只按本用例新建商家的主键清理。快照和审计必须先于绑定、消息和执行删除。
            for (String table : CLEANUP_ORDER) {
                jdbc.update("DELETE FROM " + table + " WHERE merchant_id=?", merchant);
            }
            jdbc.update("DELETE FROM merchant WHERE id=? AND merchant_code=?", merchant, namespace);
        }

        private void verifyNoResidue() {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant WHERE merchant_code=?", Long.class, namespace))
                    .as("清理本轮夹具 %s", namespace).isZero();
            if (merchant != 0) {
                for (String table : CLEANUP_ORDER) {
                    assertThat(jdbc.queryForObject(
                            "SELECT COUNT(*) FROM " + table + " WHERE merchant_id=?", Long.class, merchant))
                            .as("清理 %s 的本轮夹具 %s", table, namespace).isZero();
                }
            }
        }
    }
}
