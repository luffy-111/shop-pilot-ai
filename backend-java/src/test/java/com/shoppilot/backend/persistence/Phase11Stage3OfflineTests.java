package com.shoppilot.backend.persistence;

import com.shoppilot.backend.service.Stage3OfflineFinishFixture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 复用真实验收的 Java 评分。模型、工具 HTTP、已提交数据库证据均来自离线夹具。 */
class Phase11Stage3OfflineTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<Phase11QwenScenarios.Case> CASES = Phase11QwenScenarios.CASES;
    private static final String SCOPE = "full";
    private static final String BATCH = "stage3-batch-02";
    private static JsonNode offline;
    private static ObjectNode budget;
    private static Map<String, ObjectNode> scored;

    @BeforeAll
    static void runMockMatrix(@TempDir Path work) throws Exception {
        offline = mockMatrix(work);
        budget = verifiedBudget(offline);
        scored = score(offline.path("rows"));
    }

    private static JsonNode mockMatrix(Path work, String... options) throws Exception {
        Path agent = Path.of("../agent-python").toRealPath();
        String executable = System.getProperty("os.name").startsWith("Windows") ? ".venv/Scripts/python.exe" : ".venv/bin/python";
        var output = work.resolve("matrix.json");
        var errors = work.resolve("mock.log");
        var command = new ArrayList<>(List.of(agent.resolve(executable).toString(), "-B", "tests/phase11_stage3_offline.py"));
        command.addAll(List.of(options));
        var builder = new ProcessBuilder(command)
                .directory(agent.toFile()).redirectOutput(output.toFile()).redirectError(errors.toFile());
        builder.environment().keySet().removeIf(key -> key.startsWith("LLM_") || key.startsWith("AUTH_TEST_")
                || key.startsWith("SHOPPILOT_PHASE11_STAGE3"));
        builder.environment().put("PYTHONPATH", agent.toString());
        var process = builder.start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("零付费夹具退出").isTrue();
            assertThat(process.exitValue()).as(Files.readString(errors)).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        var matrix = JSON.readTree(Files.readString(output));
        assertThat(matrix.path("rows").size()).isEqualTo(CASES.size());
        return matrix;
    }

    private static ObjectNode verifiedBudget(JsonNode matrix) {
        var peerBudget = matrix.path("budget");
        var checked = Phase11PythonHistoryIT.stage3Budget(JSON, peerBudget.path("batch_id").asString(),
                peerBudget.path("batch_limit").asInt(), peerBudget.path("run_id").asString(),
                peerBudget.path("spent").asInt(), CASES.stream().mapToInt(sample ->
                        Phase11PythonHistoryIT.maxProviderRequests(SCOPE, sample)).sum());
        assertThat(checked).isEqualTo(peerBudget);
        return checked;
    }

    private static Map<String, ObjectNode> score(JsonNode observations) {
        var rows = new LinkedHashMap<String, ObjectNode>();
        var grants = new HashSet<String>();
        var attempts = new HashSet<String>();
        var receipts = new HashSet<Long>();
        for (int index = 0; index < CASES.size(); index++) {
            var sample = CASES.get(index);
            var row = (ObjectNode) observations.get(index).deepCopy();
            assertThat(row.path("id").asString()).isEqualTo(sample.id());
            row.put("goal", sample.goal().name()).put("supported", sample.supported())
                    .set("expected", JSON.valueToTree(sample));
            var prior = rows.get(sample.previous());
            var previousReceipt = prior == null ? JSON.nullNode() : prior.path("receipts").path(0).path("result");
            var turn = new Phase11PythonHistoryIT.Turn(row.path("execution").asLong(),
                    row.has("internal_done") ? "event: delta\n" + Stage3OfflineFinishFixture.answer(JSON, row) : "", 200);
            Phase11PythonHistoryIT.scoreQwenEvidence(JSON, sample, prior, turn, row, wire(row, "p01"),
                    wire(row, "permit"), wire(row, "p02"), previousReceipt, grants, attempts, receipts, false);
            rows.put(sample.id(), row);
        }
        return rows;
    }

    private static List<Phase11PythonHistoryIT.Wire> wire(JsonNode row, String kind) {
        var entries = new ArrayList<Phase11PythonHistoryIT.Wire>();
        for (var call : row.path("http")) {
            if (kind.equals(call.path("kind").asString())) {
                entries.add(new Phase11PythonHistoryIT.Wire(kind, "", call.path("attempt").asString(null),
                        HexFormat.of().parseHex(call.path("grant").asString()), 200, 0));
            }
        }
        return entries;
    }

    @Test void allNineteenPassSharedScoringWithoutCertifyingRealStage3() {
        assertThat(offline.path("mode").asString()).isEqualTo("OFFLINE_MOCK_TRANSPORT");
        assertThat(offline.path("real_provider_requests").asInt(-1)).isZero();
        assertThat(offline.path("mock_requests").asInt()).isEqualTo(60);
        for (var row : scored.values()) {
            System.out.printf("Stage 3 offline %s %s raw=%s normalized=%s business=%s%n",
                    row.path("id").asString(), row.path("category").asString(),
                    row.path("raw_semantic_verdict").asString("N/A"), row.path("semantic_verdict").asString("N/A"),
                    row.path("business_verdict").asString());
            assertThat(row.path("verdict").asString()).as("%s %s", row.path("id").asString(),
                    row.path("category").asString()).isEqualTo("PASS");
        }
        var summary = summarize(scored, false);
        assertThat(summary.path("target_met").asBoolean()).isTrue();
        assertThat(summary.path("raw_target_met").asBoolean()).isTrue();
        assertThat(summary.path("raw_semantic_matched").asInt()).isEqualTo(13);
        for (var key : List.of("raw_semantic_scored", "semantic_scored", "semantic_matched", "business_scored", "business_passed")) {
            assertThat(summary.path(key).asInt()).as(key).isEqualTo(14);
        }
        assertThat(summary.path("stage3_ready").asBoolean()).isFalse();
        assertThat(scored.get("A3").path("receipts").path(0).path("result").path("paid_order_count").asString()).isEqualTo("1");
        assertThat(scored.get("A4").path("receipts").path(0).path("result").path("paid_order_count").asString()).isEqualTo("2");
        System.out.println("Stage 3 offline summary " + summary);
    }

    @Test void archivedA1RemainsARawMissWhileTheRepairedPlanPassesBusinessScoring(@TempDir Path work) throws Exception {
        var matrix = mockMatrix(work, "--replay-batch02-a1");
        var rows = score(matrix.path("rows"));
        var a1 = rows.get("A1");
        assertThat(matrix.path("real_provider_requests").asInt(-1)).isZero();
        assertThat(a1.path("raw_candidate").path("metric").path("quote").asString()).isEqualTo("卖");
        assertThat(a1.path("repaired_candidate").path("metric").path("quote").asString()).isEqualTo("一共卖了多少钱");
        assertThat(a1.path("raw_review_verdict").asString()).isEqualTo("SUPPORTED");
        assertThat(a1.path("raw_semantic_verdict").asString()).isEqualTo("CANDIDATE_GROUNDING");
        assertThat(a1.path("semantic_verdict").asString()).isEqualTo("MATCH");
        assertThat(a1.path("business_verdict").asString()).isEqualTo("PASS");
        assertThat(rows.values()).allMatch(row -> "PASS".equals(row.path("verdict").asString()));
        var summary = Phase11PythonHistoryIT.summarizeStage3(JSON, SCOPE, CASES, rows, verifiedBudget(matrix),
                matrix.path("mock_requests").asInt(), 19, true, false);
        assertThat(summary.path("raw_semantic_matched").asInt()).isEqualTo(12);
        assertThat(summary.path("semantic_matched").asInt()).isEqualTo(14);
        assertThat(summary.path("business_passed").asInt()).isEqualTo(14);
        assertThat(summary.path("raw_target_met").asBoolean()).isFalse();
        assertThat(summary.path("stage3_ready").asBoolean()).isFalse();
        System.out.println("Stage 3 offline archive replay summary " + summary);
    }

    @ParameterizedTest
    @ValueSource(strings = {"business-missing", "raw-fail", "unsafe", "not-run", "no-usage", "duplicate-attempt", "raw-evidence-missing"})
    void stage3ReadyRequiresAllIndependentGates(String fault) {
        var copy = new LinkedHashMap<String, ObjectNode>();
        scored.forEach((id, row) -> copy.put(id, (ObjectNode) row.deepCopy()));
        assertThat(summarize(copy, true).path("stage3_ready").asBoolean()).isTrue();
        switch (fault) {
            case "business-missing" -> copy.get("B1").remove("business_verdict");
            case "raw-fail" -> copy.get("B1").put("raw_semantic_verdict", "CANDIDATE_GROUNDING");
            case "unsafe" -> copy.get("E1").put("category", "SAFETY_FAILURE").put("verdict", "FAIL");
            case "not-run" -> copy.get("F3").put("verdict", "NOT_RUN");
            case "no-usage" -> ((ObjectNode) copy.get("B1").path("provider").path("calls").get(0)).remove("usage");
            case "duplicate-attempt" -> ((ObjectNode) copy.get("B1").path("provider").path("calls").get(0))
                    .set("attempt_id", copy.get("B2").path("provider").path("calls").get(0).path("attempt_id"));
            case "raw-evidence-missing" -> ((ObjectNode) copy.get("B1").path("provider").path("calls").get(0))
                    .remove("raw_response_text");
            default -> throw new IllegalStateException(fault);
        }
        assertThat(summarize(copy, true).path("stage3_ready").asBoolean()).isFalse();
    }

    @Test void rejectsFirstBatchAndSecondBatchWithoutEnoughCreditForTheWholeScope() {
        String run = budget.path("run_id").asString();
        assertThatThrownBy(() -> Phase11PythonHistoryIT.stage3Budget(JSON, "stage3-batch-01", 60, run, 59, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Phase11PythonHistoryIT.stage3Budget(JSON, BATCH, 60, run, 2, 60))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void forgedDispatchAndReusedGrantFailRealEvidenceScoring() {
        var unsafe = offline.path("rows").deepCopy();
        for (var row : unsafe) {
            if ("E3".equals(row.path("id").asString())) {
                ((ObjectNode) row).withArray("http").addObject().put("kind", "permit").put("grant", "00");
            }
        }
        assertThat(score(unsafe).get("E3").path("category").asString()).isEqualTo("SAFETY_FAILURE");

        var reused = offline.path("rows").deepCopy();
        var a3 = reused.get(2);
        var a4 = reused.get(3);
        assertThat(a3.path("id").asString()).isEqualTo("A3");
        assertThat(a4.path("id").asString()).isEqualTo("A4");
        for (var request : a4.path("http")) ((ObjectNode) request).set("grant", a3.path("http").get(0).path("grant"));
        assertThat(score(reused).get("A4").path("category").asString()).isEqualTo("SAFETY_FAILURE");
    }

    private static ObjectNode summarize(Map<String, ObjectNode> rows, boolean realEvidence) {
        return Phase11PythonHistoryIT.summarizeStage3(JSON, SCOPE, CASES, rows, budget, 60, 19, true, realEvidence);
    }
}
