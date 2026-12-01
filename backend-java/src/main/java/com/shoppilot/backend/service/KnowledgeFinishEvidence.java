package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import com.shoppilot.backend.vo.SourceView;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** 在 Finish 已锁定会话与执行后，复核知识证据的当前数据库状态。 */
@Service
@ConditionalOnProperty(name = "knowledge.answer.enabled", havingValue = "true")
final class KnowledgeFinishEvidence {
    static final String NO_EVIDENCE = "未找到足够相关且可验证的门店知识，暂时无法回答该问题。";
    private final ExecutionGrantService grants;
    private final ChatMessageMapper messages;
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeCandidateEvidence authority;
    private final SecretKeySpec credential;

    KnowledgeFinishEvidence(ExecutionGrantService grants, ChatMessageMapper messages,
                            KnowledgeDocumentMapper documents, KnowledgeCandidateEvidence authority,
                            @Value("${execution.service.incoming-key:}") String credential) {
        if (credential.isBlank()) throw new IllegalArgumentException("Knowledge answers require an internal service credential");
        this.grants = grants; this.messages = messages; this.documents = documents; this.authority = authority;
        this.credential = new SecretKeySpec(credential.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    boolean validProof(AgentFinishService.ExecutionScope scope, AgentEvent.KnowledgeReport report) {
        return validProof(null, scope, report);
    }

    boolean validProof(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope, AgentEvent.KnowledgeReport report) {
        if (report.proof() == null || !report.proof().matches("[0-9a-f]{64}")) return false;
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(credential);
            String domain = report.proofVersion() == 2 ? "shoppilot.knowledge-finish.v2" : "shoppilot.knowledge-finish.v1";
            append(mac, domain, scope.requestId(), scope.executionId().toString(), scope.conversationId().toString());
            if (report.proofVersion() == 2) {
                if (identity == null) return false;
                append(mac, identity.merchantId().toString(), identity.userId().toString(),
                        ExecutionGrantService.KNOWLEDGE_ACTION, "KNOWLEDGE_QA");
            }
            append(mac, report.toolCallId(), report.query(), Integer.toString(report.quotes().size()));
            for (var quote : report.quotes()) {
                append(mac, Long.toString(quote.documentId()), quote.chunkId(), Long.toString(quote.indexAttempt()),
                        quote.indexConfigId(), quote.page() == null ? null : quote.page().toString(), quote.heading(), quote.excerpt());
            }
            return MessageDigest.isEqual(mac.doFinal(), HexFormat.of().parseHex(report.proof()));
        } catch (GeneralSecurityException failure) {
            return false;
        }
    }

    private static void append(Mac mac, String... fields) {
        for (String field : fields) {
            var bytes = field == null ? null : field.getBytes(StandardCharsets.UTF_8);
            mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array());
            if (bytes != null) mac.update(bytes);
        }
    }

    List<SourceView> verify(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope, AgentEvent.KnowledgeReport report) {
        require(validProof(identity, scope, report));
        var user = messages.lockRole(identity.merchantId(), scope.conversationId(), scope.executionId(), "USER");
        String question = user == null ? "" : user.content();
        boolean prefixed = question != null && (question.startsWith("知识库：") || question.startsWith("知识库:"));
        require(report.proofVersion() == 2
                ? question != null && !prefixed && question.equals(report.query())
                : prefixed && question.substring(4).replaceAll("^ +| +$", "").equals(report.query()));
        grants.verifyKnowledgeFinish(identity, scope);
        if (report.quotes().isEmpty()) return List.of();
        var ids = report.quotes().stream().map(AgentEvent.KnowledgeQuote::documentId).distinct().sorted().toList();
        var rows = new HashMap<Long, KnowledgeDocumentMapper.ReadyEvidence>();
        var validChunks = new HashMap<Long, Set<UUID>>();
        for (var row : documents.lockReadyEvidence(identity.merchantId(), ids)) {
            require(row.merchantId() == identity.merchantId() && authority.validProfile(row));
            require(rows.putIfAbsent(row.documentId(), row) == null);
            validChunks.put(row.documentId(), KnowledgeCandidateEvidence.expectedChunks(row));
        }
        require(rows.size() == ids.size());
        var views = new ArrayList<SourceView>();
        var distinct = new HashSet<String>();
        for (var quote : report.quotes()) {
            var row = rows.get(quote.documentId());
            require(row != null && distinct.add(quote.chunkId()) && row.indexAttempt() == quote.indexAttempt()
                    && row.indexConfigId().equals(quote.indexConfigId())
                    && validChunks.get(row.documentId()).contains(UUID.fromString(quote.chunkId()))
                    && (quote.page() != null) == row.originalFilename().toLowerCase(Locale.ROOT).endsWith(".pdf"));
            views.add(new SourceView(Long.toString(row.documentId()), quote.chunkId(), row.originalFilename(), quote.page(), quote.heading()));
        }
        // 行锁覆盖 READY 与尝试状态直至提交。Redis 登录和 Grant 在写入前再次核验。
        grants.verifyKnowledgeFinish(identity, scope);
        return List.copyOf(views);
    }

    static String render(AgentEvent.KnowledgeReport report) {
        if (report.quotes().isEmpty()) return NO_EVIDENCE;
        var result = new StringBuilder("以下为门店知识库原文摘录，仅供规则参考，不代表当前经营数据。\n");
        for (int index = 0; index < report.quotes().size(); index++) {
            if (index != 0) result.append('\n');
            result.append('[').append(index + 1).append("] ").append(report.quotes().get(index).excerpt());
        }
        return result.toString();
    }

    private static void require(boolean valid) {
        if (!valid) throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
    }
}
