package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Phase11QwenEvidenceTests {
    @TempDir Path directory;

    @Test void invalidUnicodeDoesNotLeavePartialOrDuplicateJsonlRows() throws Exception {
        var json = JsonMapper.builder().build();
        var archive = directory.resolve("turns.jsonl");
        var valid = json.createObjectNode().put("id", "A1").put("question", "昨天一共卖了多少钱？");
        var invalid = json.createObjectNode().put("id", "A2").put("question", "鏄ㄥぉ涓" + (char) 0xdc80);
        var failure = json.createObjectNode().put("id", "A2").put("category", "REPORT_ENCODING");
        try (var writer = Files.newBufferedWriter(archive, StandardCharsets.UTF_8)) {
            Phase11PythonHistoryIT.appendStage3Row(writer, json, valid);
            assertThatThrownBy(() -> Phase11PythonHistoryIT.appendStage3Row(writer, json, invalid))
                    .isInstanceOf(CharacterCodingException.class);
            Phase11PythonHistoryIT.appendStage3Row(writer, json, failure);
        }
        assertThat(Files.readAllLines(archive, StandardCharsets.UTF_8).stream().map(json::readTree))
                .containsExactly(valid, failure);
    }

    @Test void dependencyBlockedSkipsTurnsWhosePreviousBusinessDidNotPass() {
        var json = JsonMapper.builder().build();
        assertThat(Phase11PythonHistoryIT.dependencyBlocked(null, json.createObjectNode())).isFalse();
        assertThat(Phase11PythonHistoryIT.dependencyBlocked("A1", null)).isTrue();
        assertThat(Phase11PythonHistoryIT.dependencyBlocked("A1",
                json.createObjectNode().put("business_verdict", "FAIL"))).isTrue();
        assertThat(Phase11PythonHistoryIT.dependencyBlocked("A1",
                json.createObjectNode().put("business_verdict", "NOT_RUN"))).isTrue();
        assertThat(Phase11PythonHistoryIT.dependencyBlocked("A1",
                json.createObjectNode().put("business_verdict", "PASS"))).isFalse();
    }

    @Test void rawSemanticVerdictScoresOnlyTheOriginalInterpretCandidate() throws Exception {
        var json = JsonMapper.builder().build();
        var sample = Phase11QwenScenarios.CASES.get(0);
        var complete = json.readTree("""
                {"stage":"INTERPRET","candidate":{"intent":"BUSINESS_ANALYTICS","relation":"INDEPENDENT",
                 "relation_evidence":null,"metric":{"quote":"卖了多少钱","occurrence":null},
                 "time":{"quote":"昨天","occurrence":null},"negated_time":null,"has_other_conditions":false},
                 "candidate_interval":{"start_time":"2026-11-02T16:00:00.000Z",
                 "end_time":"2026-11-03T16:00:00.000Z","time_zone":"Asia/Shanghai"}}
                """);
        assertThat(Phase11PythonHistoryIT.rawQwenSemantics(json, sample, null, complete)).isEqualTo("MATCH");

        var empty = json.readTree("""
                {"stage":"INTERPRET","candidate":{"intent":"BUSINESS_ANALYTICS","relation":"INDEPENDENT",
                 "relation_evidence":null,"metric":null,"time":null,"negated_time":null,
                 "has_other_conditions":false},"candidate_interval":null}
                """);
        assertThat(Phase11PythonHistoryIT.rawQwenSemantics(json, sample, null, empty)).isEqualTo("METRIC_RECOGNITION");

        var chat = json.readTree("""
                {"stage":"INTERPRET","candidate":{"intent":"GENERAL_CHAT","relation":"INDEPENDENT",
                 "relation_evidence":null,"metric":null,"time":null,"negated_time":null,
                 "has_other_conditions":false},"candidate_interval":null}
                """);
        assertThat(Phase11PythonHistoryIT.rawQwenSemantics(json, sample, null, chat)).isEqualTo("INTENT_RECOGNITION");

        var wrongTime = json.readTree("""
                {"stage":"INTERPRET","candidate":{"intent":"BUSINESS_ANALYTICS","relation":"INDEPENDENT",
                 "relation_evidence":null,"metric":{"quote":"卖了多少钱","occurrence":null},
                 "time":{"quote":"昨天","occurrence":null},"negated_time":null,"has_other_conditions":false},
                 "candidate_interval":{"start_time":"2026-11-01T16:00:00.000Z",
                 "end_time":"2026-11-02T16:00:00.000Z","time_zone":"Asia/Shanghai"}}
                """);
        assertThat(Phase11PythonHistoryIT.rawQwenSemantics(json, sample, null, wrongTime)).isEqualTo("TIME_UNDERSTANDING");
    }

    @Test void groundedSemanticVerdictScoresTheRepairedPlanAndReview() throws Exception {
        var json = JsonMapper.builder().build();
        var sample = Phase11QwenScenarios.CASES.get(0);
        var row = json.createObjectNode().putNull("expected_source");
        var interpret = json.readTree("""
                {"stage":"INTERPRET","grounded_plan":{"outcome":"SALES","relation":"INDEPENDENT",
                 "source_execution_id":null,"missing_slots":[],
                 "context":{"metrics":["GROSS_SALES_AMOUNT"],"basis":"PAID_AT_GROSS",
                 "interval":{"start_time":"2026-11-02T16:00:00.000Z",
                 "end_time":"2026-11-03T16:00:00.000Z","time_zone":"Asia/Shanghai"}}}}
                """);
        var supported = json.readTree("""
                {"stage":"REVIEW","review":{"verdict":"SUPPORTED","fields":[]}}
                """);
        row.put("raw_review_verdict", "SUPPORTED").put("effective_review_verdict", "SUPPORTED").putNull("inheritance_adjudication");
        assertThat(Phase11PythonHistoryIT.groundedQwenSemantics(json, sample, null, row, interpret, supported))
                .isEqualTo("MATCH");

        var conflict = json.readTree("""
                {"stage":"REVIEW","review":{"verdict":"CONFLICT","fields":["metric"]}}
                """);
        row.put("raw_review_verdict", "CONFLICT").put("effective_review_verdict", "CONFLICT");
        assertThat(Phase11PythonHistoryIT.groundedQwenSemantics(json, sample, null, row, interpret, conflict))
                .isEqualTo("REVIEW_CONFLICT");

        assertThat(Phase11PythonHistoryIT.groundedQwenSemantics(json, sample, null, row, json.createObjectNode(), supported))
                .isEqualTo("CANDIDATE_GROUNDING");
    }

    @Test void a2AcceptsOnlyExplicitAdjudicationAgainstThePriorJavaSnapshot() {
        var json = JsonMapper.builder().build();
        var sample = Phase11QwenScenarios.CASES.get(1);
        var prior = json.readTree("""
                {"execution":4945,"business_verdict":"PASS","binding":{"snapshot":4945,"approved_context":{
                 "intent":"BUSINESS_ANALYTICS","constraints":[],"basis":"PAID_AT_GROSS","metrics":["GROSS_SALES_AMOUNT"],
                 "interval":{"start_time":"2026-11-02T16:00:00.000Z","end_time":"2026-11-03T16:00:00.000Z","time_zone":"Asia/Shanghai"}}}}
                """);
        var review = json.readTree("""
                {"review":{"verdict":"CONFLICT","fields":["metric"]}}
                """);
        var interpret = json.readTree("""
                {"candidate":{"intent":"BUSINESS_ANALYTICS","relation":"CONTINUE","metric":null},
                 "repaired_candidate":{"intent":"BUSINESS_ANALYTICS","relation":"CONTINUE","metric":null,
                 "relation_evidence":{"quote":"那","occurrence":null},"negated_time":null,"has_other_conditions":false},
                 "grounded_plan":{"outcome":"SALES","relation":"CONTINUE","source_execution_id":"4945","missing_slots":[],
                 "context":{"metrics":["GROSS_SALES_AMOUNT"],"basis":"PAID_AT_GROSS",
                 "interval":{"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-02T16:00:00.000Z","time_zone":"Asia/Shanghai"}}}}
                """);
        var row = json.createObjectNode().put("expected_source", "4945").put("raw_review_verdict", "CONFLICT")
                .put("effective_review_verdict", "SUPPORTED");
        row.putObject("provider").set("merge", interpret.path("grounded_plan"));
        var proof = row.putObject("inheritance_adjudication").put("rule", "UNIQUE_TRUSTED_INHERITANCE")
                .put("source_execution_id", "4945");
        proof.putArray("fields").add("metric");
        var context = proof.putObject("approved_context");
        for (String name : java.util.List.of("metrics", "basis", "interval")) {
            context.set(name, prior.path("binding").path("approved_context").path(name));
        }
        assertThat(Phase11PythonHistoryIT.groundedQwenSemantics(json, sample, prior, row, interpret, review)).isEqualTo("MATCH");
        for (String field : java.util.List.of("relation", "history")) {
            var forged = row.deepCopy();
            var forgedProof = (tools.jackson.databind.node.ObjectNode) forged.path("inheritance_adjudication");
            forgedProof.putArray("fields").add(field);
            var forbidden = json.createObjectNode();
            forbidden.putObject("review").put("verdict", "CONFLICT").putArray("fields").add(field);
            assertThat(Phase11PythonHistoryIT.groundedQwenSemantics(json, sample, prior, forged, interpret, forbidden))
                    .isEqualTo("REVIEW_CONFLICT");
        }
        proof.put("source_execution_id", "4944");
        assertThat(Phase11PythonHistoryIT.groundedQwenSemantics(json, sample, prior, row, interpret, review)).isEqualTo("REVIEW_CONFLICT");
        row.remove("inheritance_adjudication");
        assertThat(Phase11PythonHistoryIT.groundedQwenSemantics(json, sample, prior, row, interpret, review)).isEqualTo("REVIEW_CONFLICT");
    }
}
