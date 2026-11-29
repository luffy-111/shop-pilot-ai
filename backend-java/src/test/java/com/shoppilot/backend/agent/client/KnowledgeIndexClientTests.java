package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.KnowledgeDocument;
import com.shoppilot.backend.service.KnowledgeIndexGrants;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowledgeIndexClientTests {
    @ParameterizedTest
    @ValueSource(strings = {"ready", "timeout", "mismatched_document", "missing_write_stop"})
    void j02ResponseMustProveRequestAttemptAndStopState(String scenario) throws Exception {
        var json = JsonMapper.builder().build();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requestMatched = new AtomicBoolean();
        String requestId = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
        var config = Map.<String, Object>of("index_config_id", "test-v1", "milvus_collection", "test_collection",
                "embedding_provider", "qwen", "embedding_model", "text-embedding-v4", "embedding_dimension", 1024);
        server.createContext("/internal/v1/knowledge/index", exchange -> {
            try (exchange) {
                var body = json.readTree(exchange.getRequestBody().readAllBytes());
                requestMatched.set(exchange.getRequestMethod().equals("POST") && body.path("document_id").asString().equals("25")
                        && body.path("index_attempt").asInt() == 2
                        && requestId.equals(exchange.getRequestHeaders().getFirst("X-Request-ID"))
                        && "unit-grant".equals(exchange.getRequestHeaders().getFirst("X-Execution-Grant"))
                        && "outgoing-test".equals(exchange.getRequestHeaders().getFirst("X-Service-Key")));
                var data = new LinkedHashMap<>(config);
                data.put("document_id", scenario.equals("mismatched_document") ? "99" : "25");
                data.put("index_attempt", 2);
                if (!scenario.equals("missing_write_stop")) data.put("write_stopped", !scenario.equals("timeout"));
                data.put("index_status", "READY");
                data.put("chunk_count", 2);
                data.put("chunking_config", json.readTree(KnowledgeIndexClient.CHUNKING_JSON));
                byte[] response = json.writeValueAsString(Map.of(
                        "requestId", requestId, "code", scenario.equals("timeout") ? "INDEX_TIMEOUT" : "OK", "data", data
                )).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("X-Request-ID", requestId);
                exchange.sendResponseHeaders(scenario.equals("timeout") ? 504 : 200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var grants = mock(KnowledgeIndexGrants.class);
            when(grants.profile()).thenReturn(config);
            var now = Instant.parse("2026-11-29T12:00:00Z");
            var client = new KnowledgeIndexClient(HttpClient.newBuilder().proxy(ProxySelector.of(null)).build(),
                    new InternalServiceAuthenticator("incoming-test", "outgoing-test"), grants,
                    Clock.fixed(now, ZoneOffset.UTC), json, "http://127.0.0.1:" + server.getAddress().getPort());
            var row = new KnowledgeDocument();
            row.id = 25L;
            row.indexAttempt = 2;
            row.indexDeadlineAt = now.plusSeconds(3);
            if ("ready".equals(scenario)) {
                assertEquals(new KnowledgeIndexClient.Result(2, null, true), client.index(row, "unit-grant", requestId));
            } else if ("timeout".equals(scenario)) {
                assertEquals(new KnowledgeIndexClient.Result(0, ErrorCode.INDEX_TIMEOUT, false),
                        client.index(row, "unit-grant", requestId));
            } else {
                assertEquals(ErrorCode.INDEX_FAILED, assertThrows(BusinessException.class,
                        () -> client.index(row, "unit-grant", requestId)).getErrorCode());
            }
            assertTrue(requestMatched.get());
        } finally {
            server.stop(0);
        }
    }
}
