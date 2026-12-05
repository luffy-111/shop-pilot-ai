package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ReadRequest;
import tools.jackson.databind.JsonNode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Set;

/** V15 V2 公开请求中的显式轮次动作。 */
public record TurnRequest(Action action, Ref clarification) {
    public static final String PROFILE = "p11-context-v1";
    private static final Set<String> BASIC = Set.of("conversation_id", "client_request_id", "content", "action");
    private static final Set<String> WITH_REF = Set.of("conversation_id", "client_request_id", "content", "action", "clarification_ref");

    public enum Action { TURN, NEW_TOPIC, ANSWER, ABANDON }

    public record Ref(String id, long version) {
        public Ref {
            requireRequestId(id);
            if (version < 1) throw invalid();
        }
    }

    public static void requireRequestId(String id) {
        if (id == null || !id.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) throw invalid();
    }

    public TurnRequest {
        if (action == null || (action == Action.ANSWER || action == Action.ABANDON) != (clarification != null)) {
            throw invalid();
        }
    }

    public static StartExecutionCommand parse(JsonNode body) {
        if (body == null || !body.isObject() || !BASIC.equals(body.propertyNames()) && !WITH_REF.equals(body.propertyNames())) {
            throw invalid();
        }
        Action action;
        try {
            action = Action.valueOf(text(body, "action"));
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
        Ref ref = null;
        if (body.has("clarification_ref")) {
            var node = body.get("clarification_ref");
            if (!node.isObject() || !node.propertyNames().equals(Set.of("id", "version"))) throw invalid();
            ref = new Ref(text(node, "id"), ReadRequest.positiveId(text(node, "version")));
        }
        var command = new StartExecutionCommand(ReadRequest.positiveId(text(body, "conversation_id")),
                text(body, "client_request_id"), text(body, "content"), new TurnRequest(action, ref));
        command.validate();
        return command;
    }

    public static byte[] fingerprint(StartExecutionCommand command) {
        command.validate();
        var turn = command.turn();
        if (turn == null) throw invalid();
        var ref = turn.clarification();
        return digest(PROFILE, command.content(), command.conversationId().toString(), command.clientRequestId(),
                turn.action().name(), ref == null ? null : ref.id(), ref == null ? null : Long.toString(ref.version()));
    }

    /** UTF-8 字节使用四字节大端长度前缀，-1 表示 null。 */
    public static byte[] digest(String... fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                byte[] bytes = field == null ? null : field.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array());
                if (bytes != null) digest.update(bytes);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static String text(JsonNode node, String field) {
        var value = node.get(field);
        if (value == null || !value.isString()) throw invalid();
        return value.stringValue();
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.PARAM_INVALID);
    }
}
