package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.KnowledgeIndexClient;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.KnowledgeDocument;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeDocumentsTests {
    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");
    private static final String REQUEST = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final String STORED_CHUNKING = "{\"strategy\":\"paragraph-v1\",\"size\":800,\"overlap\":100,\"index_config_id\":\"test-config\"}";
    private static final ExecutionIdentity IDENTITY = new ExecutionIdentity(101L, 7L,
            new LoginSessionService.SessionIdentity("unit:" + "a".repeat(64), "offline", 7L, 101L, "MERCHANT_ADMIN"));
    private final KnowledgeDocumentMapper mapper = mock(KnowledgeDocumentMapper.class);
    private final KnowledgeIndexGrants grants = mock(KnowledgeIndexGrants.class);
    private final KnowledgeIndexClient indexer = mock(KnowledgeIndexClient.class);
    @TempDir Path root;
    KnowledgeDocuments service;

    @BeforeEach
    void setup() throws Exception {
        service = new KnowledgeDocuments(mapper, grants, indexer, Clock.fixed(NOW, ZoneOffset.UTC), root.toString());
        when(grants.issue(eq(IDENTITY), any(), eq(REQUEST), nullable(Long.class))).thenReturn("test-grant");
        when(grants.collection()).thenReturn("test_collection");
        when(grants.storedChunkingConfig()).thenReturn(STORED_CHUNKING);
    }

    @Test
    void sameTenantCanViewButForeignMerchantCannot() {
        when(mapper.findOwned(101, 25)).thenReturn(row("READY"));
        var view = service.detail(101, 25);
        assertEquals("READY", view.get("index_status"));
        assertFalse(view.containsKey("storage_key"));
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> service.detail(202, 25)).getErrorCode());
        verifyNoInteractions(indexer);
    }

    @Test
    void invalidUploadIsRejectedBeforeFileOrIndexDispatch() throws Exception {
        var bad = new MockMultipartFile("file", "../private.md", "text/markdown", new byte[]{1});
        assertEquals(ErrorCode.PARAM_INVALID,
                assertThrows(BusinessException.class, () -> service.upload(IDENTITY, bad, REQUEST)).getErrorCode());
        verifyNoInteractions(mapper, indexer);
        try (var entries = Files.list(root)) { assertEquals(0, entries.count()); }
    }

    @Test
    void readyRequiresCurrentAttemptAndOriginalRemainsImmutable() throws Exception {
        var visible = row("READY");
        byte[] original = "document".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(mapper.insert(any())).thenAnswer(call -> {
            KnowledgeDocument doc = call.getArgument(0);
            doc.id = 25L;
            visible.storageKey = doc.storageKey;
            assertEquals("PROCESSING", doc.indexStatus);
            assertEquals(1, doc.indexAttempt);
            assertArrayEquals(original, Files.readAllBytes(root.resolve(doc.storageKey)));
            return 1;
        });
        when(indexer.index(any(), eq("test-grant"), eq(REQUEST))).thenReturn(new KnowledgeIndexClient.Result(1, null, true));
        when(mapper.ready(101, 25, 1, NOW, 1, "test_collection", STORED_CHUNKING)).thenReturn(1);
        when(mapper.findOwned(101, 25)).thenReturn(visible);
        var view = service.upload(IDENTITY, new MockMultipartFile("file", "policy.md", "text/markdown", original), REQUEST);
        assertEquals("READY", view.get("index_status"));
        var order = inOrder(mapper, grants, indexer);
        order.verify(mapper).insert(any());
        order.verify(grants).issue(eq(IDENTITY), any(), eq(REQUEST), isNull());
        order.verify(indexer).index(any(), eq("test-grant"), eq(REQUEST));
        order.verify(grants).checkIdentity(IDENTITY);
        order.verify(mapper).ready(101, 25, 1, NOW, 1, "test_collection", STORED_CHUNKING);
        verify(grants).revoke("test-grant");
        assertArrayEquals(original, Files.readAllBytes(root.resolve(visible.storageKey)));
    }

    @Test
    void unconfirmedOldAttemptCannotDispatchAnotherWrite() throws Exception {
        var doc = row("FAILED");
        Files.writeString(root.resolve(doc.storageKey), "old");
        when(mapper.findOwned(101, 25)).thenReturn(doc);
        doThrow(new BusinessException(ErrorCode.INDEX_PREVIOUS_ATTEMPT_UNCERTAIN)).when(grants).requireStopped(doc);
        assertEquals(ErrorCode.INDEX_PREVIOUS_ATTEMPT_UNCERTAIN, assertThrows(BusinessException.class,
                () -> service.retry(IDENTITY, 25, 1, REQUEST)).getErrorCode());
        verify(mapper, never()).retry(anyLong(), anyLong(), anyLong(), any(), any());
        verifyNoInteractions(indexer);
    }

    @Test
    void lostRetryRaceDoesNotDispatch() throws Exception {
        var doc = row("FAILED");
        Files.writeString(root.resolve(doc.storageKey), "old");
        when(mapper.findOwned(101, 25)).thenReturn(doc);
        assertEquals(ErrorCode.INDEX_ATTEMPT_CONFLICT, assertThrows(BusinessException.class,
                () -> service.retry(IDENTITY, 25, 1, REQUEST)).getErrorCode());
        verifyNoInteractions(indexer);
    }

    @Test
    void transportTimeoutFailsCurrentAttemptWithoutCertifyingStop() throws Exception {
        var doc = row("FAILED");
        Files.writeString(root.resolve(doc.storageKey), "old");
        when(mapper.findOwned(101, 25)).thenReturn(doc);
        when(mapper.retry(101, 25, 1, NOW, NOW.plusSeconds(120))).thenReturn(1);
        when(indexer.index(doc, "test-grant", REQUEST)).thenThrow(new BusinessException(ErrorCode.INDEX_TIMEOUT));
        when(mapper.fail(eq(101L), eq(25L), eq(2L), eq(NOW), eq("INDEX_TIMEOUT"), anyString())).thenReturn(1);
        var error = assertThrows(BusinessException.class, () -> service.retry(IDENTITY, 25, 1, REQUEST));
        assertEquals(ErrorCode.INDEX_TIMEOUT, error.getErrorCode());
        verify(grants, never()).recordStopped(any());
        verify(grants).issue(IDENTITY, doc, REQUEST, 1L);
        verify(grants).revoke("test-grant");
    }

    private static KnowledgeDocument row(String state) {
        var doc = new KnowledgeDocument();
        doc.id = 25L;
        doc.merchantId = 101L;
        doc.originalFilename = "policy.md";
        doc.storageKey = "a".repeat(32) + ".md";
        doc.indexAttempt = 1;
        doc.indexStatus = state;
        return doc;
    }
}
