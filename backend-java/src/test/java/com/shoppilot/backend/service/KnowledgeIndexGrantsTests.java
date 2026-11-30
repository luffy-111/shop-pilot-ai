package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.KnowledgeDocument;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeIndexGrantsTests {
    @Test
    @SuppressWarnings("unchecked")
    void grantIsStoredByDigestAndAValidContextCanConsumeItOnlyOnce() {
        var now = Instant.parse("2026-11-29T10:00:00Z");
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var key = new AtomicReference<String>();
        var value = new AtomicReference<String>();
        when(values.setIfAbsent(anyString(), anyString(), eq(Duration.ofSeconds(120)))).thenAnswer(call -> {
            key.set(call.getArgument(0));
            value.set(call.getArgument(1));
            return true;
        });
        when(values.get(anyString())).thenAnswer(call -> key.get().equals(call.getArgument(0)) ? value.get() : null);
        doAnswer(call -> value.getAndSet(null) == null ? 0L : 1L)
                .when(redis).execute(any(RedisScript.class), anyList(), anyString(), anyString());

        var auth = mock(LoginAuthenticationService.class);
        var documents = mock(KnowledgeDocumentMapper.class);
        var session = new LoginSessionService.SessionIdentity("session:" + "a".repeat(64), "unit-session", 7L, 101L, "MERCHANT_ADMIN");
        when(auth.authenticateSession(session)).thenReturn(new LoginPrincipal(new UserView("7", "101", "test", "Test", "MERCHANT_ADMIN", "ACTIVE")));
        var json = JsonMapper.builder().build();
        var service = new KnowledgeIndexGrants(redis, json, new SecureRandom(),
                Clock.fixed(now, ZoneOffset.UTC), auth, documents, "session:", "test-dense-v1", "test_collection");
        var doc = new KnowledgeDocument();
        doc.id = 25L;
        doc.merchantId = 101L;
        doc.indexAttempt = 2;
        doc.indexStatus = "PROCESSING";
        doc.indexDeadlineAt = now.plusSeconds(120);
        doc.fileType = "MARKDOWN";
        doc.storageKey = "a".repeat(32) + ".md";
        doc.fileSize = 15;
        doc.contentSha256 = "a".repeat(64);
        when(documents.findOwned(101, 25)).thenReturn(doc);

        final String id = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
        String raw = service.issue(new ExecutionIdentity(101L, 7L, session), doc, id, 1L);
        assertTrue(key.get().endsWith(ExecutionGrantService.digest(raw)));
        assertFalse(value.get().contains(raw));
        assertEquals(ErrorCode.EXECUTION_SCOPE_DENIED, assertThrows(BusinessException.class,
                () -> service.context(raw, 25, 1, id)).getErrorCode());
        assertNotNull(value.get());
        var payload = service.context(raw, 25, 2, id);
        assertEquals("101", payload.get("merchant_id"));
        assertEquals(1L, payload.get("cleanup_attempt"));
        assertEquals(List.of("context.read", "knowledge.index"), payload.get("allowed_actions"));
        assertEquals("test-dense-v1", json.readTree(service.storedChunkingConfig()).path("index_config_id").asString());
        assertEquals(800, json.readTree(service.storedChunkingConfig()).path("size").asInt());
        assertEquals(ErrorCode.EXECUTION_GRANT_INVALID, assertThrows(BusinessException.class,
                () -> service.context(raw, 25, 2, id)).getErrorCode());
    }
}
