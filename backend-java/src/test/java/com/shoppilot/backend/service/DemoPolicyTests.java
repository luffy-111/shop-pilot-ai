package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.LoginAuthFilter;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.web.ApiErrorWriter;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DemoPolicyTests {
    final JdbcTemplate db = mock(JdbcTemplate.class);
    final DemoPolicy policy = new DemoPolicy(db, 42, 51, 8, 4, 2, 45, 2, 100, 500, 10, 5);
    final LoginPrincipal demo = new LoginPrincipal(new UserView("51", "42", "demo", "演示", "MERCHANT_ADMIN", "ACTIVE"), true);

    @Test
    void reservesRoundedCandidateOnceOnStartDay() {
        var candidate = new DemoPolicy(db, 42, 51, 8, 4, 2, 45, 2, 100, 500, 7, 1);
        var start = Instant.parse("2026-12-20T15:59:59Z");
        var day = LocalDate.parse("2026-12-20");
        when(db.queryForObject(anyString(), eq(Long.class), eq(42L), eq(51L))).thenReturn(0L);
        when(db.queryForObject(anyString(), org.mockito.ArgumentMatchers.<RowMapper<long[]>>any(),
                eq(42L), eq(51L), eq(day))).thenReturn(new long[]{7, 28, 471}, new long[]{7, 28, 472});
        when(db.update(anyString(), eq(801L), eq(42L), eq(51L), eq(day), eq(4), eq(2), eq(29L))).thenReturn(1);
        assertThat(candidate.deadline(start)).isEqualTo(Instant.parse("2026-12-20T16:00:44Z"));
        candidate.reserve(801L, start);
        verify(db).update(anyString(), eq(801L), eq(42L), eq(51L), eq(day), eq(4), eq(2), eq(29L));
        assertThatThrownBy(() -> candidate.deadline(start)).isInstanceOf(BusinessException.class);
    }

    @Test
    void countsAllReservationsEvenWithoutFinalUsage() {
        var candidate = new DemoPolicy(db, 42, 51, 8, 4, 2, 45, 2, 100, 500, 7, 1);
        var start = Instant.parse("2026-12-23T01:00:00Z");
        var day = LocalDate.parse("2026-12-23");
        var reserved = new java.util.HashSet<Long>();
        when(db.queryForObject(anyString(), eq(Long.class), eq(42L), eq(51L))).thenReturn(0L);
        // 模拟仅有预留、没有完成用量的执行。日累计不得依赖成功状态或用量表。
        when(db.queryForObject(contains("FROM demo_reservation WHERE merchant_id=? AND user_id=? AND day_cn=?"),
                org.mockito.ArgumentMatchers.<RowMapper<long[]>>any(), eq(42L), eq(51L), eq(day)))
                .thenAnswer(call -> {
                    assertThat(call.<String>getArgument(0).strip()).endsWith("day_cn=?").contains("SUM(cost_fen)");
                    return new long[]{reserved.size(), reserved.size() * 4L, reserved.size() * 29L};
                });
        when(db.update(startsWith("INSERT INTO demo_reservation"), anyLong(), eq(42L), eq(51L),
                eq(day), eq(4), eq(2), eq(29L))).thenAnswer(call -> reserved.add(call.getArgument(1)) ? 1 : 0);
        for (long id = 1; id <= 8; id++) {
            candidate.deadline(start);
            candidate.reserve(id, start);
        }
        assertThat(reserved.size() * 29).isEqualTo(232);
        assertThatThrownBy(() -> candidate.deadline(start)).isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsUnderfundedOrUnapprovedProfilesOnlyForBoundDemo() {
        for (int[] p : new int[][]{{4,2,6,1}, {4,2,7,0}, {4,2,-1,1}, {5,2,7,1}, {4,3,7,1}}) {
            assertThatThrownBy(() -> new DemoPolicy(db, 42, 51, 8, p[0], p[1], 45, 2, 100, 500, p[2], p[3]))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(new DemoPolicy(db, 0, 0, 8, 4, 2, 45, 2, 100, 500, 0, 0).limits(42, 51, 801)).isNull();
        var large = new DemoPolicy(db, 42, 51, 8, 4, 2, 45, 2, 100, 500, Integer.MAX_VALUE, Integer.MAX_VALUE);
        when(db.queryForObject(anyString(), eq(Long.class), eq(42L), eq(51L))).thenReturn(0L);
        when(db.queryForObject(anyString(), org.mockito.ArgumentMatchers.<RowMapper<long[]>>any(),
                eq(42L), eq(51L), any(LocalDate.class))).thenReturn(new long[3]);
        assertThatThrownBy(() -> large.deadline(Instant.EPOCH)).isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST products", "PATCH products/1", "DELETE products/1", "POST orders",
            "PUT orders/1", "DELETE orders/1", "POST orders/1/cancel", "POST orders/1/pay", "POST refunds",
            "POST knowledge/documents", "DELETE knowledge/documents/1", "POST knowledge/documents/1/reindex",
            "GET admin", "GET users", "POST users", "GET orders/../admin"})
    void filterDeniesBeforeBusinessDispatch(String spec) throws Exception {
        var auth = mock(LoginAuthenticationService.class);
        when(auth.authenticate(anyString())).thenReturn(demo);
        var filter = new LoginAuthFilter(auth, new ApiErrorWriter(JsonMapper.builder().build()));
        ReflectionTestUtils.setField(filter, "demo", policy);
        var parts = spec.split(" ");
        var request = new MockHttpServletRequest(parts[0], "/api/v1/" + parts[1]);
        request.addHeader("Authorization", "Bearer " + "A".repeat(43));
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("演示账号禁止派发此操作"));
        assertThat(response.getStatus()).isEqualTo(403);
    }

    @Test
    void pinsBothIdsAndPreservesRegularMerchants() {
        policy.authorize(demo, "GET", "/api/v1/products/1");
        policy.authorize(demo, "GET", "/api/v1/demo/quota");
        policy.authorize(demo, "POST", "/api/v1/conversations");
        policy.authorize(demo, "POST", "/api/v1/chat/stream");
        policy.authorize(demo, "GET", "/api/v1/agent-executions/2");
        assertThat(policy.isBoundDemo(demo)).isTrue();
        var regular = new UserView("99", "7", "regular", "商家", "MERCHANT_ADMIN", "ACTIVE");
        assertThat(policy.isBoundDemo(new LoginPrincipal(regular))).isFalse();
        policy.authorize(new LoginPrincipal(regular), "POST", "/api/v1/knowledge/documents");
        policy.authorize(new LoginPrincipal(new UserView("99", "7", "demo", "", "MERCHANT_ADMIN", "ACTIVE")),
                "POST", "/api/v1/knowledge/documents");
        for (var wrong : new UserView[]{
                new UserView("51", "7", "demo", "", "MERCHANT_ADMIN", "ACTIVE"),
                new UserView("99", "42", "demo", "", "MERCHANT_ADMIN", "ACTIVE"),
                new UserView("51", "42", "regular", "", "MERCHANT_ADMIN", "ACTIVE")}) {
            assertThatThrownBy(() -> policy.authorize(new LoginPrincipal(wrong, true), "GET", "/api/v1/orders"))
                    .isInstanceOf(BusinessException.class);
        }
        assertThat(policy.limits(7, 99, 1)).isNull();
        verifyNoInteractions(db);
    }

    @Test
    void rejectsOverBudgetBeforeExecutionAndUsesShanghaiDay() {
        Instant now = Instant.parse("2026-12-13T16:00:00Z");
        when(db.queryForObject(anyString(), org.mockito.ArgumentMatchers.<RowMapper<long[]>>any(),
                eq(42L), eq(51L), eq(LocalDate.parse("2026-12-14"))))
                .thenReturn(new long[]{7, 96, 455}, new long[]{8, 0, 0}, new long[]{0, 97, 0},
                        new long[]{0, 0, 456}, new long[]{0, 0, 0});
        when(db.queryForObject(anyString(), eq(Long.class), eq(42L), eq(51L))).thenReturn(1L, 0L, 0L, 0L, 2L);
        assertThat(policy.deadline(now)).isEqualTo(now.plusSeconds(45));
        for (int i=0; i<4; i++) {
            assertThatThrownBy(() -> policy.deadline(now)).isInstanceOf(BusinessException.class);
        }
        assertThatThrownBy(() -> new DemoPolicy(db, 42, 51, 8, 4, 2, 45, 2, 100, 500, 0, 5))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
