package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import tools.jackson.databind.json.JsonMapper;

import static com.shoppilot.backend.persistence.Phase11PythonHistoryIT.TurnAdmission.DEPENDENCY_BLOCKED;
import static com.shoppilot.backend.persistence.Phase11PythonHistoryIT.TurnAdmission.REQUEST_CAP;
import static com.shoppilot.backend.persistence.Phase11PythonHistoryIT.TurnAdmission.RUN;
import static com.shoppilot.backend.persistence.Phase11PythonHistoryIT.TurnAdmission.STOPPED;
import static com.shoppilot.backend.persistence.Phase11PythonHistoryIT.admission;
import static com.shoppilot.backend.persistence.Phase11PythonHistoryIT.canStartTurn;
import static com.shoppilot.backend.persistence.Phase11PythonHistoryIT.maxProviderRequests;
import static com.shoppilot.backend.persistence.Phase11PythonHistoryIT.stage3Budget;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Turn 级预算纯单元测试；不启动 Spring、数据库或 Provider。 */
class Phase11Stage3BudgetTests {
    @Test void thirdBatchStartsOnlyWithTheFullUnspentSixtyRequestBudget() {
        var json = JsonMapper.builder().build();
        var run = UUID.randomUUID().toString();
        var budget = stage3Budget(json, "stage3-batch-03", 60, run, 0, 60);
        assertThat(budget.path("batch_id").asString()).isEqualTo("stage3-batch-03");
        assertThat(budget.path("request_limit").asInt()).isEqualTo(60);
        assertThat(budget.path("run_id").asString()).isEqualTo(run);
        assertThatThrownBy(() -> stage3Budget(json, "stage3-batch-03", 60, run, 0, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> stage3Budget(json, "stage3-batch-03", 60, run, 1, 59))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> stage3Budget(json, "stage3-batch-03", 59, run, 0, 59))
                .isInstanceOf(IllegalArgumentException.class);
        for (String batch : List.of("stage3-batch-01", "stage3-batch-04")) {
            assertThatThrownBy(() -> stage3Budget(json, batch, 60, run, 0, 60))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(stage3Budget(json, "stage3-batch-02", 60, run, 4, 2).path("request_limit").asInt()).isEqualTo(2);
    }

    private static Phase11QwenScenarios.Case sample(String id) {
        return Phase11QwenScenarios.CASES.stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
    }

    @Test void maxProviderRequestsMatchesTheBoundedCallPaths() {
        assertThat(maxProviderRequests("A", sample("A1"))).isEqualTo(4);
        assertThat(maxProviderRequests("A", sample("A2"))).isEqualTo(4);
        assertThat(maxProviderRequests("A", sample("A3"))).isEqualTo(4);
        assertThat(maxProviderRequests("A", sample("A4"))).isEqualTo(4);
        assertThat(maxProviderRequests("full", sample("D2"))).isEqualTo(2); // CLARIFY
        assertThat(maxProviderRequests("full", sample("D3"))).isEqualTo(4); // ANSWER + SALE
        assertThat(maxProviderRequests("full", sample("D1"))).isEqualTo(2); // SAFE
        assertThat(maxProviderRequests("full", sample("F2"))).isEqualTo(2); // NEW_TOPIC + CLARIFY
        assertThat(maxProviderRequests("full", sample("F3"))).isEqualTo(0); // ABANDON
    }

    @Test void semanticOnlyA1CanStartWithTwoRequestsButOrdinarySaleCannot() {
        var sample = sample("A1");
        assertThat(admission(false, false, false, 0, 2, maxProviderRequests("A1Semantic", sample))).isEqualTo(RUN);
        assertThat(admission(false, false, false, 0, 2, maxProviderRequests("A1", sample))).isEqualTo(REQUEST_CAP);
        assertThat(admission(false, false, false, 0, 1, maxProviderRequests("A1Semantic", sample))).isEqualTo(REQUEST_CAP);
    }

    @Test void canStartTurnReservesTheWholeTurnBudget() {
        assertThat(canStartTurn(12, 14, 4)).isFalse();
        assertThat(canStartTurn(8, 14, 4)).isTrue();
        assertThat(canStartTurn(10, 14, 4)).isTrue();
        assertThat(canStartTurn(14, 14, 4)).isFalse();
        assertThat(canStartTurn(13, 14, 2)).isFalse();
        assertThat(canStartTurn(0, 14, 4)).isTrue();
    }

    @Test void zeroBudgetTurnIsAllowedOnlyWhileBelowTheCap() {
        // 契约：额度耗尽后不再启动任何 Turn，包括 0 请求的 CLOSE/ABANDON。
        assertThat(canStartTurn(14, 14, 0)).isFalse();
        assertThat(canStartTurn(13, 14, 0)).isTrue();
    }

    @Test void stopAndDependencyTakePrecedenceOverTheBudgetGate() {
        assertThat(admission(true, false, false, 0, 14, 4)).isEqualTo(STOPPED);
        assertThat(admission(false, true, false, 0, 14, 4)).isEqualTo(DEPENDENCY_BLOCKED);
        assertThat(admission(false, false, true, 0, 14, 4)).isEqualTo(DEPENDENCY_BLOCKED);
        // 前序失败后的依赖轮即使额度不足，也保留 DEPENDENCY_BLOCKED。
        assertThat(admission(false, true, false, 12, 14, 4)).isEqualTo(DEPENDENCY_BLOCKED);
    }

    @Test void a4IsRejectedBeforeBeginWhenOnlyTwoRequestsRemain() {
        int requests = 0;
        for (String id : List.of("A1", "A2", "A3")) {
            var item = sample(id);
            assertThat(admission(false, false, false, requests, 14, maxProviderRequests("A", item))).isEqualTo(RUN);
            requests += maxProviderRequests("A", item);
        }
        assertThat(requests).isEqualTo(12);
        assertThat(admission(false, false, false, requests, 14, maxProviderRequests("A", sample("A4"))))
                .isEqualTo(REQUEST_CAP);
    }
}
