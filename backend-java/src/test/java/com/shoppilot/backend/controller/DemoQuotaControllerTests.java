package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginAuthFilter;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.GlobalExceptionHandler;
import com.shoppilot.backend.common.web.ApiErrorWriter;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.DemoPolicy;
import com.shoppilot.backend.service.DemoQuotaService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GET /api/v1/demo/quota 契约、权限边界、上海日界线与 503 异常映射测试。 */
class DemoQuotaControllerTests {
    private static final String DEMO_TOKEN = "A".repeat(42) + "A";
    private static final String REGULAR_TOKEN = "B".repeat(42) + "A";
    private static final String ADMIN_TOKEN = "C".repeat(42) + "A";

    private JdbcTemplate db;
    private LoginAuthenticationService auth;
    private PlatformTransactionManager txManager;

    private final LoginPrincipal demo = new LoginPrincipal(
            new UserView("51", "42", "demo", "演示访客", "MERCHANT_ADMIN", "ACTIVE"), true);
    private final LoginPrincipal regular = new LoginPrincipal(
            new UserView("99", "7", "regular", "正式商家", "MERCHANT_ADMIN", "ACTIVE"), false);
    private final LoginPrincipal admin = new LoginPrincipal(
            new UserView("1", null, "shop-root", "平台管理员", "SYSTEM_ADMIN", "ACTIVE"), false);

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        auth = mock(LoginAuthenticationService.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(auth.authenticate(DEMO_TOKEN)).thenReturn(demo);
        when(auth.authenticate(REGULAR_TOKEN)).thenReturn(regular);
        when(auth.authenticate(ADMIN_TOKEN)).thenReturn(admin);
    }

    private MockMvc mvcWith(DemoPolicy policy, Clock clock) {
        var writer = new ApiErrorWriter(JsonMapper.builder().build());
        var filter = new LoginAuthFilter(auth, writer);
        ReflectionTestUtils.setField(filter, "demo", policy);
        var controller = new DemoQuotaController(new DemoQuotaService(policy, clock, txManager));
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler(writer))
                .addFilters(new RequestIdFilter(writer), filter)
                .build();
    }

    @Test
    void returnsReadOnlySharedQuotaSnapshotFromServerConfigAndShanghaiDay() throws Exception {
        // 服务端配置 6 次（非硬编码 8），验证返回实际配置上限与剩余次数，且无任何写操作或敏感计费明细。
        var policy = new DemoPolicy(db, 42, 51, 6, 4, 2, 45, 2, 100, 500, 7, 1);
        Clock beforeMidnight = Clock.fixed(Instant.parse("2026-12-24T15:59:59.123Z"), ZoneOffset.UTC);
        when(db.queryForObject(contains("FROM demo_reservation"), eq(Long.class),
                eq(42L), eq(51L), eq(LocalDate.parse("2026-12-24")))).thenReturn(2L);

        mvcWith(policy, beforeMidnight).perform(get("/api/v1/demo/quota")
                        .header("Authorization", "Bearer " + DEMO_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.business_date").value("2026-12-24"))
                .andExpect(jsonPath("$.data.time_zone").value("Asia/Shanghai"))
                .andExpect(jsonPath("$.data.daily_questions_limit").value(6))
                .andExpect(jsonPath("$.data.used_questions").value(2))
                .andExpect(jsonPath("$.data.remaining_questions").value(4))
                .andExpect(jsonPath("$.data.shared").value(true))
                .andExpect(jsonPath("$.data.snapshot_at").value("2026-12-24T15:59:59.123Z"))
                .andExpect(jsonPath("$.data.cost_fen").doesNotExist())
                .andExpect(jsonPath("$.data.daily_fen").doesNotExist())
                .andExpect(jsonPath("$.data.chat_calls").doesNotExist());

        verify(db, never()).update(anyString(), any(Object[].class));

        // 跨越上海零点（16:00:00Z = 次日 00:00:00 Asia/Shanghai），日界线切至 2026-12-25，耗尽时剩余归零且不出现负数。
        Clock afterMidnight = Clock.fixed(Instant.parse("2026-12-24T16:00:00.000Z"), ZoneOffset.UTC);
        when(db.queryForObject(contains("FROM demo_reservation"), eq(Long.class),
                eq(42L), eq(51L), eq(LocalDate.parse("2026-12-25")))).thenReturn(8L);

        mvcWith(policy, afterMidnight).perform(get("/api/v1/demo/quota")
                        .header("Authorization", "Bearer " + DEMO_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.business_date").value("2026-12-25"))
                .andExpect(jsonPath("$.data.daily_questions_limit").value(6))
                .andExpect(jsonPath("$.data.used_questions").value(8))
                .andExpect(jsonPath("$.data.remaining_questions").value(0));
    }

    @Test
    void enforcesAuthScopeMethodAndParameterBoundaries() throws Exception {
        var policy = new DemoPolicy(db, 42, 51, 8, 4, 2, 45, 2, 100, 500, 7, 1);
        var mvc = mvcWith(policy, Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC));

        // 未登录 → 401
        mvc.perform(get("/api/v1/demo/quota"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));

        // 普通商家 → 403 EXECUTION_SCOPE_DENIED（不查询 demo_reservation）
        mvc.perform(get("/api/v1/demo/quota").header("Authorization", "Bearer " + REGULAR_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EXECUTION_SCOPE_DENIED"));

        // 平台管理员 → 403 MERCHANT_SCOPE_REQUIRED
        mvc.perform(get("/api/v1/demo/quota").header("Authorization", "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));

        // 非 GET 方法 → DemoPolicy 403 拒绝
        mvc.perform(post("/api/v1/demo/quota").header("Authorization", "Bearer " + DEMO_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EXECUTION_SCOPE_DENIED"));

        // 携带查询参数（如尝试注入 merchant_id）→ 400 PARAM_INVALID
        mvc.perform(get("/api/v1/demo/quota?merchant_id=7").header("Authorization", "Bearer " + DEMO_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PARAM_INVALID"));

        verifyNoInteractions(db);
    }

    @Test
    void mapsDatabaseUnavailabilityToHttp503WithoutExposingFakeZero() throws Exception {
        var policy = new DemoPolicy(db, 42, 51, 8, 4, 2, 45, 2, 100, 500, 7, 1);
        var mvc = mvcWith(policy, Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC));
        when(db.queryForObject(contains("FROM demo_reservation"), eq(Long.class),
                eq(42L), eq(51L), eq(LocalDate.parse("2026-12-24"))))
                .thenThrow(new DataAccessResourceFailureException("mysql down"));

        mvc.perform(get("/api/v1/demo/quota").header("Authorization", "Bearer " + DEMO_TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
    }
}
