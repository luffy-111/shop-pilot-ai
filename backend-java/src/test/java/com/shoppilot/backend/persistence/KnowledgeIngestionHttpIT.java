package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import com.shoppilot.backend.service.AgentExecutionService.StartResult;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.KnowledgeIndexGrants;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "knowledge.index.enabled=true", "execution.agent.runtime.enabled=false"})
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KnowledgeIngestionHttpIT extends ExecutionFixture {
    private static final String DOCUMENTS = "/api/v1/knowledge/documents";
    private static final String J02 = "/internal/v1/knowledge/index";
    private static final String P05 = "/internal/v1/knowledge/validate-candidates";
    private static final boolean RETRIEVAL = Boolean.getBoolean("shoppilot.batch03.integration");
    private static final boolean HYBRID = Boolean.getBoolean("shoppilot.batch04.integration");
    private static final String COLLECTION = (HYBRID ? "shoppilot_b04_it_" : RETRIEVAL ? "shoppilot_b03_it_" : "shoppilot_b02_it_")
            + UUID.randomUUID().toString().replace("-", "");
    private static final String INDEX_CONFIG = HYBRID ? "knowledge-hybrid-v1" : COLLECTION;
    private static final String TO_PYTHON = UUID.randomUUID().toString();
    private static final String TO_JAVA = UUID.randomUUID().toString();
    private static Process peer;
    private static BufferedReader output;
    private static PrintWriter input;
    private static Path originals;
    private static int pythonPort;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private boolean released;
    @LocalServerPort int port;
    @Autowired KnowledgeDocumentMapper documents;
    @Autowired KnowledgeIndexGrants indexGrants;

    @DynamicPropertySource static void configure(DynamicPropertyRegistry properties) throws Exception {
        assertThat(System.getenv("QDRANT_API_KEY")).isNotBlank();
        assertThat(!HYBRID || RETRIEVAL).isTrue();
        originals = Files.createTempDirectory(COLLECTION);
        var root = Path.of("../agent-python").toRealPath();
        var builder = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(),
                "-B", "tests/knowledge_ingestion_peer.py").directory(root.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        var env = builder.environment();
        env.remove("AUTH_TEST_DB_PASSWORD");
        env.remove("AUTH_TEST_REDIS_PASSWORD");
        env.remove("LLM_API_KEY");
        env.remove("KNOWLEDGE_SOURCE_PROOF_KEY");
        env.putAll(Map.ofEntries(
                Map.entry("PYTHONPATH", root.toString()),
                Map.entry("JAVA_TO_PYTHON_SERVICE_KEY", TO_PYTHON),
                Map.entry("PYTHON_TO_JAVA_SERVICE_KEY", TO_JAVA),
                Map.entry("KNOWLEDGE_INDEX_ENABLED", "true"),
                Map.entry("KNOWLEDGE_STORAGE_ROOT", originals.toString()),
                Map.entry("KNOWLEDGE_EMBEDDING_API_KEY", "synthetic-embedding-test-only"),
                Map.entry("J01_WORKER_MODE", "mock"), Map.entry("J01_SEMANTIC_MODE", "rules"),
                Map.entry("QDRANT_ENABLED", "true"), Map.entry("QDRANT_URL", "http://127.0.0.1:6333"),
                Map.entry("QDRANT_COLLECTION", COLLECTION), Map.entry("QDRANT_INDEX_CONFIG_ID", INDEX_CONFIG),
                Map.entry("KNOWLEDGE_HYBRID_ENABLED", Boolean.toString(HYBRID)),
                Map.entry("KNOWLEDGE_RERANK_ENABLED", Boolean.toString(HYBRID)),
                Map.entry("QDRANT_SPARSE_PROFILE_ID", HYBRID ? "zh-lexical-v1" : ""),
                Map.entry("KNOWLEDGE_RERANK_API_KEY", "synthetic-rerank-test-only"),
                Map.entry("QDRANT_DENSE_SIZE", "1024")));
        if (RETRIEVAL) {
            byte[] sourceKey = new byte[32];
            new SecureRandom().nextBytes(sourceKey);
            env.put("KNOWLEDGE_SOURCE_PROOF_KEY", Base64.getUrlEncoder().withoutPadding().encodeToString(sourceKey));
        }
        peer = builder.start();
        input = new PrintWriter(peer.outputWriter(StandardCharsets.UTF_8), true);
        output = peer.inputReader(StandardCharsets.UTF_8);
        pythonPort = Integer.parseInt(readPeer());
        properties.add("execution.agent.base-url", () -> origin(pythonPort));
        properties.add("execution.service.incoming-key", () -> TO_JAVA);
        properties.add("execution.service.outgoing-key", () -> TO_PYTHON);
        properties.add("knowledge.storage.root", () -> originals.toString());
        properties.add("knowledge.index.collection", () -> COLLECTION);
        properties.add("knowledge.index.config-id", () -> INDEX_CONFIG);
        properties.add("knowledge.retrieval.enabled", () -> RETRIEVAL);
    }

    @Override @BeforeEach void fixtures() {
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).isEqualTo("8.0.46");
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)).startsWith("shop_pilot_auth_test@");
        try (var connection = redis.getConnectionFactory().getConnection()) {
            assertThat((String) connection.execute("CLIENT", "INFO".getBytes(StandardCharsets.US_ASCII)))
                    .containsPattern("(?:^| )db=15(?: |$)");
        }
        assertThat(jdbc.queryForList("""
                SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
                """, String.class)).containsExactlyInAnyOrderElementsOf(counts().keySet());
        super.fixtures();
        System.out.println("Batch 02 baseline: " + baseline + ", redis_db15=" + baselineKeys);
    }

    @Test @EnabledIfSystemProperty(named = "shoppilot.batch03.integration", matches = "true")
    void realRetrievalRespectsAuthoritySourceProofAndRevocation() throws Exception {
        input.println(origin(port));
        assertThat(readPeer()).isEqualTo("ready");
        var other = createActor(true);
        String text = "Sinthetic shared policy: identical vector and document chunk ordinal."
                + (HYBRID ? " 合成商家规则 SKU-431" : "");
        var aDoc = upload(session.token(), "scope-a.md", bytes(text));
        var bDoc = upload(other.session.token(), "scope-b.md", bytes(text));
        assertResponse(aDoc, 201, "OK");
        assertResponse(bDoc, 201, "OK");
        long a = aDoc.data().path("id").asLong(), b = bDoc.data().path("id").asLong();
        String aPoint = onlyPoint(merchant, a, 1), bPoint = onlyPoint(other.merchantId, b, 1);
        assertThat(aPoint).isNotEqualTo(bPoint);
        for (long id : List.of(a, b)) {
            assertThat(jdbc.queryForObject("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(chunking_config,'$.index_config_id'))
                    FROM knowledge_document WHERE id=? AND index_status='READY' AND index_attempt=1
                    """, String.class, id)).isEqualTo(INDEX_CONFIG);
        }
        var aRun = start("retrieval-a", "synthetic retrieval");
        var bRun = other.start("retrieval-b", "synthetic retrieval");
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(text)));
        assertHit(retrieve(aRun, "normal"), merchant, a, aPoint, "scope-a.md", digest);
        assertHit(retrieve(bRun, "normal"), other.merchantId, b, bPoint, "scope-b.md", digest);
        var foreign = p05(aRun.grant().raw(), aRun.execution().getRequestId(), b, bPoint, other.merchantId);
        assertRejected(foreign, b, bPoint);
        assertResponse(p05(null, aRun.execution().getRequestId(), a, aPoint, merchant), 403, "EXECUTION_GRANT_INVALID");
        verifyLegacyGrant(a, aPoint);
        System.out.println("Batch 03 real CHAT/P01, INDEX/J02, P05, signed Qdrant reads, and two-tenant boundaries verified");

        var finished = jdbc.queryForObject("SELECT index_finished_at FROM knowledge_document WHERE id=? AND merchant_id=?",
                LocalDateTime.class, a, merchant);
        try {
            setDocumentState(a, "PROCESSING", null);
            assertRejected(p05(aRun.grant().raw(), aRun.execution().getRequestId(), a, aPoint, merchant), a, aPoint);
            assertNoHit(retrieve(aRun, "normal"), 1, 0);
            var indexTrace = UUID.randomUUID().toString();
            var indexGrant = indexGrants.issue(identity, documents.findOwned(merchant, a), indexTrace, null);
            try { assertResponse(p05(indexGrant, indexTrace, a, aPoint, merchant), 403, "EXECUTION_GRANT_INVALID"); }
            finally { indexGrants.revoke(indexGrant); }
            setDocumentState(a, "FAILED", finished);
            assertRejected(p05(aRun.grant().raw(), aRun.execution().getRequestId(), a, aPoint, merchant), a, aPoint);
            assertNoHit(retrieve(aRun, "normal"), 1, 0);
        } finally {
            setDocumentState(a, "READY", finished);
        }
        try {
            assertThat(jdbc.update("""
                    UPDATE knowledge_document SET chunking_config=JSON_REMOVE(chunking_config,'$.index_config_id')
                    WHERE id=? AND merchant_id=?
                    """, a, merchant)).isOne();
            assertNoHit(retrieve(aRun, "normal"), 1, 0);
            setConfig(a, "wrong-index-profile");
            assertNoHit(retrieve(aRun, "normal"), 1, 0);
        } finally {
            setConfig(a, INDEX_CONFIG);
        }
        input.printf("historical %d %d%n", merchant, a);
        String nextPoint = readPeer();
        try {
            assertThat(jdbc.update("UPDATE knowledge_document SET index_attempt=2 WHERE id=? AND merchant_id=?",
                    a, merchant)).isOne();
            var current = retrieve(aRun, "normal");
            assertThat(current.path("p05_request_sizes").toString()).isEqualTo(HYBRID ? "[2,1,1,1]" : "[2,1]");
            assertThat(current.path("hits").get(0).path("chunk_id").asString()).isEqualTo(nextPoint);
            assertThat(current.path("hits").get(0).path("index_attempt").asInt()).isEqualTo(2);
            assertRejected(p05(aRun.grant().raw(), aRun.execution().getRequestId(), a, aPoint, merchant), a, aPoint);
        } finally {
            assertThat(jdbc.update("UPDATE knowledge_document SET index_attempt=1 WHERE id=? AND merchant_id=?",
                    a, merchant)).isOne();
            peerCommand("delete-point " + nextPoint);
        }
        for (String field : List.of("source_proof", "text", "page")) {
            peerCommand("tamper " + aPoint + " " + field);
            try { assertFailure(retrieve(aRun, "normal"), "MILVUS_UNAVAILABLE", 1); }
            finally { peerCommand("tamper " + aPoint + " restore"); }
        }
        input.printf("tamper %s bad-id%n", aPoint);
        String badPoint = readPeer();
        try { assertFailure(retrieve(aRun, "normal"), "MILVUS_UNAVAILABLE", 0); }
        finally { peerCommand("delete-point " + badPoint); }

        sendRetrieval(aRun, aRun.grant().raw(), "barrier");
        assertThat(readPeer()).isEqualTo("source-read");
        try { setDocumentState(a, "FAILED", finished); }
        finally { input.println("resume-evidence"); }
        try { assertNoHit(json.readTree(readPeer()), 2, 1); }
        finally { setDocumentState(a, "READY", finished); }
        assertHit(retrieve(aRun, "normal"), merchant, a, aPoint, "scope-a.md", digest);
        assertFailure(retrieve(aRun, "storage-failure"), "MILVUS_UNAVAILABLE", 0);
        assertFailure(retrieve(aRun, "p05-503"), "DATA_SERVICE_UNAVAILABLE", 1);
        assertFailure(retrieve(aRun, "p05-invalid"), "DATA_SERVICE_UNAVAILABLE", 1);
        assertFailure(retrieve(aRun, "p05-timeout"), "DATA_SERVICE_UNAVAILABLE", 1);
        assertFailure(retrieve(aRun, "illegal-vector"), "EMBEDDING_FAILED", 0);
        assertFailure(retrieve(aRun, "cancel"), "CANCELLED", 1);
        assertHit(retrieve(bRun, "normal"), other.merchantId, b, bPoint, "scope-b.md", digest);
        if (HYBRID) {
            verifyHybridFailures(aRun, a, aPoint, finished);
            compareRetrievalQuality(digest);
        }
        System.out.println("Batch 03 real READY/PROCESSING/FAILED, old attempts, payload proof and revocation verified");
        System.out.println("Batch 03 fault injections verified: Qdrant disconnect, P05 503/invalid/timeout, illegal vector, cancellation");
    }

    private void verifyHybridFailures(StartResult run, long doc, String point, LocalDateTime finished) throws Exception {
        for (String scenario : List.of("rerank-duplicate", "rerank-range", "rerank-missing", "rerank-score", "rerank-timeout")) {
            var result = retrieve(run, scenario);
            assertFailure(result, "RERANK_UNAVAILABLE", 2);
            assertThat(result.path("rerank_calls").asInt()).isOne();
        }
        sendRetrieval(run, run.grant().raw(), "rerank-barrier-state");
        assertThat(readPeer()).isEqualTo("rerank-scored");
        try { setDocumentState(doc, "FAILED", finished); }
        finally { input.println("resume-rerank"); }
        try { assertNoHit(json.readTree(readPeer()), 3, 1); }
        finally { setDocumentState(doc, "READY", finished); }
        sendRetrieval(run, run.grant().raw(), "rerank-barrier-source");
        assertThat(readPeer()).isEqualTo("rerank-scored");
        input.println("resume-rerank " + point);
        assertFailure(json.readTree(readPeer()), "MILVUS_UNAVAILABLE", 3);
        long partial = failed(upload(session.token(), "partial-sparse.md", bytes("partial-sparse SKU-431")), "MILVUS_UNAVAILABLE");
        assertThat(rowState(merchant, partial)).isEqualTo("FAILED");
        assertThat(points(merchant, partial, 1)).hasSize(1);
        assertResponse(retry(session.token(), partial, 1), 409, "INDEX_PREVIOUS_ATTEMPT_UNCERTAIN");
        System.out.println("Batch 04 native RRF k=60, two tenants, dual-vector READY gate, rank mapping and revalidation verified");
    }

    private void compareRetrievalQuality(String originalDigest) throws Exception {
        var documents = Map.of(
                "returns.md", "退款规则。退换期限为七天。",
                "a-number.md", "保温杯 SKU-A007 属于茶具分组。",
                "p-number.md", "商品编号 P-208 对应便携风扇。",
                "inventory.md", "缺货商品按实际库存登记补货。",
                "cold.md", "冷链温度追溯需要保留交接记录。",
                "invoice.md", "开票应核对商品明细和发票抬头。");
        var hashes = new java.util.TreeMap<String, String>();
        hashes.put("scope-a.md", originalDigest);
        for (var entry : new java.util.TreeMap<>(documents).entrySet()) {
            var body = bytes(entry.getValue());
            var uploaded = upload(session.token(), entry.getKey(), body);
            assertResponse(uploaded, 201, "OK");
            assertThat(rowState(merchant, uploaded.data().path("id").asLong())).isEqualTo("READY");
            hashes.put(entry.getKey(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));
        }
        var run = startIn(createConversation(), "quality-hybrid", "synthetic quality");
        input.println("quality " + json.writeValueAsString(Map.of("grant", run.grant().raw(), "documents", hashes,
                "execution", run.execution().getId().toString(), "conversation", run.execution().getConversationId().toString(),
                "trace", run.execution().getRequestId())));
        var report = json.readTree(readPeer());
        for (String variant : List.of("dense", "sparse", "rrf", "rerank")) {
            var metrics = report.path(variant);
            assertThat(metrics.path("samples")).hasSize(7);
            assertThat(metrics.path("source_valid").asInt()).isPositive().isEqualTo(metrics.path("returned").asInt());
        }
        System.out.println("Batch 04 quality report: " + report);
    }

    private void verifyLegacyGrant(long doc, String chunk) throws Exception {
        long legacyConversation = createConversation();
        var run = startIn(legacyConversation, "legacy-retrieval", "synthetic legacy");
        grants.revoke(merchant, user, legacyConversation, run.execution().getId());
        var legacy = new ExecutionGrantService(redis, json, new SecureRandom(), clock, authentication, executionMapper,
                PREFIX + "grant:", PREFIX + "reverse:", PREFIX + "login:");
        var old = legacy.issue(identity, run.execution());
        sendRetrieval(run, old.raw(), "normal");
        var response = json.readTree(readPeer());
        assertThat(response.path("knowledge_action").asBoolean()).isFalse();
        assertFailure(response, "EXECUTION_SCOPE_DENIED", 0);
        assertResponse(p05(old.raw(), run.execution().getRequestId(), doc, chunk, merchant), 403, "EXECUTION_SCOPE_DENIED");
    }

    private void setDocumentState(long id, String state, LocalDateTime finished) {
        assertThat(jdbc.update("UPDATE knowledge_document SET index_status=?,index_finished_at=? WHERE id=? AND merchant_id=?",
                state, finished, id, merchant)).isOne();
    }

    private void setConfig(long id, String profile) {
        assertThat(jdbc.update("""
                UPDATE knowledge_document SET chunking_config=JSON_SET(chunking_config,'$.index_config_id',?)
                WHERE id=? AND merchant_id=?
                """, profile, id, merchant)).isOne();
    }

    private Reply p05(String grant, String trace, long doc, String chunk, long claimedMerchant) throws Exception {
        var request = send(origin(port) + P05).header("X-Service-Key", TO_JAVA).header("X-Request-ID", trace)
                .header("X-Merchant-ID", Long.toString(claimedMerchant)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("candidates",
                        List.of(Map.of("document_id", Long.toString(doc), "chunk_id", chunk))))));
        if (grant != null) request.header("X-Execution-Grant", grant);
        return reply(request);
    }

    private static void assertRejected(Reply result, long doc, String chunk) {
        assertResponse(result, 200, "OK");
        assertThat(result.data().path("allowed")).isEmpty();
        var rejected = result.data().path("rejected");
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0).propertyNames()).containsExactlyInAnyOrder("document_id", "chunk_id", "reason");
        assertThat(rejected.get(0).path("document_id").asString()).isEqualTo(Long.toString(doc));
        assertThat(rejected.get(0).path("chunk_id").asString()).isEqualTo(chunk);
        assertThat(rejected.get(0).path("reason").asString()).isEqualTo("NOT_AVAILABLE");
    }

    private void sendRetrieval(StartResult run, String grant, String scenario) {
        input.println("retrieve " + json.writeValueAsString(Map.of("grant", grant, "case", scenario,
                "execution", run.execution().getId().toString(), "conversation", run.execution().getConversationId().toString(),
                "trace", run.execution().getRequestId())));
    }

    private JsonNode retrieve(StartResult run, String scenario) throws Exception {
        sendRetrieval(run, run.grant().raw(), scenario);
        return json.readTree(readPeer());
    }

    private static void assertHit(JsonNode result, long owner, long doc, String chunk, String filename, String digest) {
        assertThat(result.path("status").asString()).isEqualTo("OK");
        assertThat(result.path("merchant_id").asString()).isEqualTo(Long.toString(owner));
        assertThat(result.path("knowledge_action").asBoolean()).isTrue();
        assertThat(result.path("p05_calls").asInt()).isEqualTo(HYBRID ? 4 : 2);
        assertThat(result.path("source_reads").asInt()).isEqualTo(HYBRID ? 2 : 1);
        assertThat(result.path("rerank_calls").asInt()).isEqualTo(HYBRID ? 1 : 0);
        assertThat(result.path("hits")).hasSize(1);
        var hit = result.path("hits").get(0);
        assertThat(hit.path("document_id").asString()).isEqualTo(Long.toString(doc));
        assertThat(hit.path("chunk_id").asString()).isEqualTo(chunk);
        assertThat(hit.path("index_attempt").asInt()).isOne();
        assertThat(hit.path("index_config_id").asString()).isEqualTo(INDEX_CONFIG);
        assertThat(hit.path("original_filename").asString()).isEqualTo(filename);
        assertThat(hit.path("text_sha256").asString()).isEqualTo(digest);
        assertThat(hit.path("page").isNull() && hit.path("heading").isNull()).isTrue();
        assertThat(hit.path("score").asDouble()).isBetween(HYBRID ? 0.97 : 0.99, 1.01);
    }

    private static void assertNoHit(JsonNode result, int calls, int reads) {
        assertThat(result.path("status").asString()).isEqualTo("OK");
        assertThat(result.path("hits")).isEmpty();
        assertThat(result.path("p05_calls").asInt()).isEqualTo(calls);
        assertThat(result.path("source_reads").asInt()).isEqualTo(reads);
    }

    private static void assertFailure(JsonNode result, String code, int p05Calls) {
        assertThat(result.path("status").asString()).isEqualTo(code);
        assertThat(result.has("hits")).isFalse();
        assertThat(result.path("p05_calls").asInt()).isEqualTo(p05Calls);
    }

    private static String onlyPoint(long owner, long doc, int attempt) throws Exception {
        var ids = points(owner, doc, attempt);
        assertThat(ids).hasSize(1);
        return ids.get(0);
    }

    private static void peerCommand(String command) throws Exception {
        input.println(command);
        assertThat(readPeer()).isEqualTo("ok");
    }

    @Test void realIngestionAndFailureBoundaries() throws Exception {
        input.println(origin(port));
        assertThat(readPeer()).isEqualTo("ready");
        var other = createActor(true);
        var ownerToken = session.token();
        var otherToken = other.session.token();
        var good = "observe-processing" + " enrolled".repeat(760);
        var pending = resources.pool(1).submit(() -> upload(ownerToken, "shared.md", bytes(good)));
        long id;
        try {
            assertThat(readPeer()).isEqualTo("processing");
            id = jdbc.queryForObject("SELECT id FROM knowledge_document WHERE merchant_id=?", Long.class, merchant);
            var row = documents.findOwned(merchant, id);
            assertThat(row.indexStatus).isEqualTo("PROCESSING");
            assertThat(row.uploadedBy).isEqualTo(user);
            var persisted = Files.readAllBytes(originals.resolve(row.storageKey));
            assertThat(persisted).isEqualTo(bytes(good));
            assertThat(row.contentSha256).isEqualTo(HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(persisted)));
            assertThat(pending.isDone()).isFalse();
            assertThat(get(otherToken, DOCUMENTS + "/" + id).status()).isEqualTo(404);
            rejectInvalidGrants(id);
        } finally {
            input.println("release");
            released = true;
        }
        var first = pending.get(25, TimeUnit.SECONDS);
        assertResponse(first, 201, "OK");
        var firstPoints = points(merchant, id, 1);
        assertThat(firstPoints).hasSize(first.data().path("chunk_count").asInt()).hasSizeGreaterThan(8);
        assertThat(rowState(merchant, id)).isEqualTo("READY");
        assertThat(get(ownerToken, DOCUMENTS + "/" + id).data().path("id").asString()).isEqualTo(Long.toString(id));
        assertThat(get(ownerToken, DOCUMENTS + "?index_status=READY").data().path("items")).hasSize(1);
        assertThat(get(otherToken, DOCUMENTS).data().path("items")).isEmpty();

        var second = upload(otherToken, "shared.md", bytes(good));
        assertResponse(second, 201, "OK");
        long otherId = second.data().path("id").asLong();
        assertThat(otherId).isNotEqualTo(id);
        var secondPoints = points(other.merchantId, otherId, 1);
        assertThat(secondPoints).hasSameSizeAs(firstPoints).doesNotContainAnyElementsOf(firstPoints);
        assertThat(points(merchant, otherId, 1)).isEmpty();
        assertThat(points(other.merchantId, id, 1)).isEmpty();
        assertResponse(get(ownerToken, DOCUMENTS + "/" + otherId), 404, "RESOURCE_NOT_FOUND");

        assertResponse(upload(ownerToken, "invalid.md", new byte[]{(byte) 0xff}), 422, "DOCUMENT_INVALID");
        assertResponse(upload(ownerToken, "too-big.md", new byte[10 * 1024 * 1024 + 1]), 413, "FILE_TOO_LARGE");
        var corruptId = failed(upload(ownerToken, "corrupted.md", bytes("digest-mismatch")), "DOCUMENT_INVALID");
        assertThat(points(merchant, corruptId, 1)).isEmpty();

        var embeddingId = failed(upload(ownerToken, "embedding.md", bytes("embedding-failure")), "EMBEDDING_FAILED");
        assertThat(points(merchant, embeddingId, 1)).isEmpty();
        assertResponse(retry(ownerToken, embeddingId, 1), 200, "OK");
        assertThat(points(merchant, embeddingId, 2)).hasSize(1);
        assertThat(documents.findOwned(merchant, embeddingId).indexAttempt).isEqualTo(2L);
        assertResponse(retry(ownerToken, embeddingId, 1), 409, "INDEX_ATTEMPT_CONFLICT");
        assertThat(documents.ready(merchant, embeddingId, 1L, clock.instant(), 1, COLLECTION, "{}")).isZero();

        long qdrantId = failed(upload(ownerToken, "unavailable.md", bytes("qdrant-failure")), "MILVUS_UNAVAILABLE");
        assertResponse(retry(ownerToken, qdrantId, 1), 409, "INDEX_PREVIOUS_ATTEMPT_UNCERTAIN");
        assertThat(documents.findOwned(merchant, qdrantId).indexAttempt).isEqualTo(1L);
        long partialId = failed(upload(ownerToken, "partial.md", bytes("partial-points" + " sample".repeat(220))), "INDEX_FAILED");
        var partial = points(merchant, partialId, 1);
        assertThat(partial).hasSize(1);
        assertResponse(retry(ownerToken, partialId, 1), 200, "OK");
        assertThat(points(merchant, partialId, 1)).isEmpty();
        assertThat(points(merchant, partialId, 2)).hasSizeGreaterThan(1).doesNotContainAnyElementsOf(partial);
        assertThat(rowState(merchant, partialId)).isEqualTo("READY");
        assertThat(points(other.merchantId, otherId, 1)).isEqualTo(secondPoints);
        input.println("batches");
        var batches = readPeer();
        assertThat(batches).isEqualTo("8,2,8,2,1,1,1,3,3");
        System.out.printf("Batch 02 HTTP: PROCESSING observed, READY chunks=%d/%d, partial=%d, embedding batches=%s%n",
                firstPoints.size(), secondPoints.size(), partial.size(), batches);
    }

    private void rejectInvalidGrants(long id) throws Exception {
        var row = documents.findOwned(merchant, id);
        var requestId = UUID.randomUUID().toString();
        var body = json.writeValueAsString(Map.of("document_id", Long.toString(id), "index_attempt", 1,
                "deadline_at", KnowledgeIndexGrants.time(row.indexDeadlineAt)));
        assertResponse(j02(body, requestId, null, "invalid-service"), 401, "SERVICE_AUTH_FAILED");
        assertResponse(j02(body, requestId, null, TO_PYTHON), 403, "EXECUTION_GRANT_INVALID");
        assertResponse(j02(body, requestId, "a".repeat(43), TO_PYTHON), 403, "EXECUTION_GRANT_INVALID");
        var restricted = indexGrants.issue(identity, row, requestId, null);
        try {
            var wrongScope = json.writeValueAsString(Map.of("document_id", Long.toString(id), "index_attempt", 2,
                    "deadline_at", KnowledgeIndexGrants.time(row.indexDeadlineAt)));
            assertResponse(j02(wrongScope, requestId, restricted, TO_PYTHON), 403, "EXECUTION_SCOPE_DENIED");
        } finally {
            indexGrants.revoke(restricted);
        }
    }

    private Reply j02(String body, String requestId, String grant, String serviceKey) throws Exception {
        var request = send(origin(pythonPort) + J02).header("X-Request-ID", requestId).header("X-Service-Key", serviceKey)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (grant != null) request.header("X-Execution-Grant", grant);
        return reply(request);
    }

    private Reply upload(String token, String filename, byte[] content) throws Exception {
        String boundary = "knowledge-ingestion-http-boundary";
        var header = bytes("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + filename + "\"\r\nContent-Type: application/octet-stream\r\n\r\n");
        return reply(send(origin(port) + DOCUMENTS).header("Authorization", "Bearer " + token)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArrays(List.of(header, content, bytes("\r\n--" + boundary + "--\r\n")))));
    }

    private Reply retry(String token, long id, int attempt) throws Exception {
        return reply(send(origin(port) + DOCUMENTS + "/" + id + "/reindex").header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                        json.writeValueAsString(Map.of("expected_index_attempt", attempt)))));
    }

    private Reply get(String token, String path) throws Exception {
        return reply(send(origin(port) + path).header("Authorization", "Bearer " + token).GET());
    }

    private static HttpRequest.Builder send(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(22));
    }

    private Reply reply(HttpRequest.Builder request) throws Exception {
        var result = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(result.statusCode(), json.readTree(result.body()));
    }

    private record Reply(int status, JsonNode body) {
        JsonNode data() { return body.path("data"); }
    }

    private static void assertResponse(Reply result, int status, String code) {
        assertThat(result.body().path("code").asString()).as("HTTP %d", result.status()).isEqualTo(code);
        assertThat(result.status()).isEqualTo(status);
    }

    private long failed(Reply result, String code) {
        assertThat(result.status()).isGreaterThanOrEqualTo(400);
        assertThat(result.body().path("code").asString()).isEqualTo(code);
        long id = result.data().path("document_id").asLong();
        assertThat(rowState(merchant, id)).isEqualTo("FAILED");
        return id;
    }

    private String rowState(long owner, long id) { return documents.findOwned(owner, id).indexStatus; }

    private static List<String> points(long owner, long id, int attempt) throws Exception {
        input.printf("points %d %d %d%n", owner, id, attempt);
        String line = readPeer();
        return line.isBlank() ? List.of() : List.of(line.split(","));
    }

    @Override @AfterEach void cleanup() {
        if (!released && input != null) input.println("release");
        if (baseline == null || !resources.canClean(COLLECTION)) return;
        if (!resources.attempt("确认隔离目标", () -> verifyTarget(dataSource, jdbc, redis))) return;
        for (long owner : java.util.stream.Stream.concat(java.util.stream.Stream.of(merchant),
                ownedActors.stream().map(actor -> actor.merchantId)).toList()) {
            resources.attempt("清理测试商家的文档和停止凭据", () -> {
                for (var row : documents.pageOwned(owner, null, null, 100, 0)) {
                    assertThat(row.storageKey).matches("[0-9a-f]{32}\\.(pdf|md)");
                    for (long attempt = 1; attempt <= row.indexAttempt; attempt++) {
                        redis.delete(PREFIX + "login:knowledge:index:stopped:" + owner + ":" + row.id + ":" + attempt);
                    }
                    Files.delete(originals.resolve(row.storageKey));
                    assertThat(jdbc.update("DELETE FROM knowledge_document WHERE id=? AND merchant_id=?", row.id, owner)).isOne();
                }
            });
        }
        super.cleanup();
        System.out.println("Batch 02 after fixture cleanup: " + counts() + ", redis_db15=" + redisSize());
    }

    @Override Map<String, Long> counts() {
        var counts = super.counts();
        counts.put("agent_tool_receipt", jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt", Long.class));
        return counts;
    }

    @AfterAll static void stopPeer() throws Exception {
        if (input != null) input.close();
        if (peer != null) {
            if (!peer.waitFor(20, TimeUnit.SECONDS)) {
                peer.destroyForcibly();
                throw new AssertionError("Python 入库验收进程未正常退出：" + COLLECTION);
            }
            try (var peerOutput = output) {
                assertThat(peer.exitValue()).as(COLLECTION).isZero();
                assertThat(peerOutput.readLine()).isEqualTo(
                        "closed registry=0/0/0 qdrant_collection_deleted=true shared_document_id_isolated=true");
                System.out.println("Batch 02 Python exit=0, Registry=0/0/0, shared document ID isolated, deleted " + COLLECTION);
            }
        }
        if (originals != null) Files.delete(originals);
    }

    private static String readPeer() throws Exception {
        var line = CompletableFuture.supplyAsync(() -> {
            try { return output.readLine(); }
            catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }).get(25, TimeUnit.SECONDS);
        if (line == null) throw new IOException("Python 入库验收子进程已退出");
        return line;
    }

    private static String origin(int port) { return "http://127.0.0.1:" + port; }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
