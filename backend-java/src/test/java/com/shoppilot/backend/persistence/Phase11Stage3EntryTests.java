package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class Phase11Stage3EntryTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String BATCH = "stage3-batch-02";
    private static final String RUN = "00000000-0000-4000-8000-000000000001";

    @ParameterizedTest
    @ValueSource(strings = {"METRIC_RECOGNITION", "BUSINESS_CHAIN", "SAFETY_FAILURE", "INFRASTRUCTURE", "BATCH_REQUEST_CAP"})
    void firstFailedOrBudgetBlockedTurnStopsEveryLaterTurn(String category) {
        var first = JSON.createObjectNode().put("category", category)
                .put("verdict", category.equals("BATCH_REQUEST_CAP") ? "NOT_RUN" : "FAIL");
        String reason = Phase11PythonHistoryIT.stage3StopReason(first, 4, 60);
        assertThat(reason).isEqualTo(category);
        int dispatched = 0;
        for (var sample : Phase11QwenScenarios.CASES.subList(1, 19)) {
            var next = JSON.createObjectNode().put("id", sample.id());
            var gate = Phase11PythonHistoryIT.admission(reason != null, sample.previous() != null, false, 4, 60, 4);
            if (gate == Phase11PythonHistoryIT.TurnAdmission.RUN) {
                dispatched++;
                continue;
            }
            Phase11PythonHistoryIT.markStage3Skipped(next, gate, reason, "A1");
            assertThat(next.path("verdict").asString()).isEqualTo("NOT_RUN");
            assertThat(next.path("category").asString()).isEqualTo("BATCH_STOPPED");
            assertThat(next.path("batch_stop_reason").asString()).isEqualTo(category);
            assertThat(next.path("batch_stopped_after").asString()).isEqualTo("A1");
        }
        assertThat(dispatched).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SAFE_REJECTION", "LEGAL_CLARIFICATION", "VERIFIED_SALE"})
    void passingVerdictsAndRawOnlyMissesDoNotStop(String category) {
        var row = JSON.createObjectNode().put("category", category).put("verdict", "PASS")
                .put("raw_semantic_verdict", "CANDIDATE_GROUNDING");
        assertThat(Phase11PythonHistoryIT.stage3StopReason(row, 4, 60)).isNull();
        assertThat(Phase11PythonHistoryIT.stage3StopReason(row, 60, 60)).isEqualTo("BATCH_REQUEST_CAP");
    }

    @Test
    void normalShutdownRecordsObservedCountsAndConfirmsClosure() {
        var report = Phase11PythonHistoryIT.stage3ShutdownEvidence(JSON, BATCH, RUN, 0, false, "closed 4 0 0 0");
        var parsed = JSON.readTree(JSON.writeValueAsString(report));
        assertThat(parsed.path("closure_confirmed").asBoolean()).isTrue();
        assertThat(parsed.path("provider_requests").asInt()).isEqualTo(4);
        System.out.println("Stage 3 shutdown NORMAL " + parsed);
    }

    @Test
    void abnormalShutdownPreservesExitAndResourceCountsWithoutConfirmingClosure() {
        var nonzero = Phase11PythonHistoryIT.stage3ShutdownEvidence(JSON, BATCH, RUN, 7, false, "closed 4 1 2 3");
        assertThat(nonzero.path("closure_confirmed").asBoolean()).isFalse();
        assertThat(nonzero.path("exit_code").asInt()).isEqualTo(7);
        assertThat(nonzero.path("active_slots").asInt()).isEqualTo(1);
        assertThat(nonzero.path("pending_tasks").asInt()).isEqualTo(2);
        assertThat(nonzero.path("unconfirmed_resources").asInt()).isEqualTo(3);
        var timeout = Phase11PythonHistoryIT.stage3ShutdownEvidence(JSON, BATCH, RUN, null, true, null);
        assertThat(timeout.path("closure_confirmed").asBoolean()).isFalse();
        assertThat(timeout.path("exit_code").isNull()).isTrue();
        assertThat(timeout.path("provider_requests").isNull()).isTrue();
        System.out.println("Stage 3 shutdown NONZERO " + nonzero);
        System.out.println("Stage 3 shutdown TIMEOUT " + timeout);
    }
}
