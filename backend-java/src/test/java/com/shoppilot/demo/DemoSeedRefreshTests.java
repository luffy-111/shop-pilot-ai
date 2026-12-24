package com.shoppilot.demo;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DemoSeed refresh 参数解析、锚点口径与前置安全边界单元测试。 */
class DemoSeedRefreshTests {

    @Test
    void parsesRefreshArgumentsWithSafeDryRunDefault() {
        assertThat(DemoSeed.parseRefreshApply(new String[]{"refresh"})).isFalse();
        assertThat(DemoSeed.parseRefreshApply(new String[]{"refresh", "--dry-run"})).isFalse();
        assertThat(DemoSeed.parseRefreshApply(new String[]{"refresh", "--apply"})).isTrue();

        for (String[] invalid : new String[][]{
                {},
                {"seed"},
                {"refresh", "--force"},
                {"refresh", "--dry-run", "--apply"},
                {"refresh", "--apply", "--extra"}
        }) {
            assertThatThrownBy(() -> DemoSeed.parseRefreshApply(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void computesFixedShanghaiAnchorAcrossDayMonthAndLeapBoundaries() {
        // 同一上海自然日（2026-12-24）的不同毫秒时刻锚点完全一致：2026-12-23 23:00:00 Asia/Shanghai = 2026-12-23T15:00:00Z。
        Instant morning = Instant.parse("2026-12-24T00:00:00.123Z");
        Instant lastMs = Instant.parse("2026-12-24T15:59:59.999Z");
        Instant expectedDay24 = Instant.parse("2026-12-23T15:00:00Z");
        assertThat(DemoSeed.targetAnchor(morning)).isEqualTo(expectedDay24);
        assertThat(DemoSeed.targetAnchor(lastMs)).isEqualTo(expectedDay24);

        // 跨越上海零点（2026-12-24T16:00:00Z = 2026-12-25 00:00:00 Asia/Shanghai）后，锚点精确前进 24 小时。
        Instant nextShanghaiDay = Instant.parse("2026-12-24T16:00:00Z");
        assertThat(DemoSeed.targetAnchor(nextShanghaiDay)).isEqualTo(Instant.parse("2026-12-24T15:00:00Z"));
        assertThat(Duration.between(DemoSeed.targetAnchor(lastMs), DemoSeed.targetAnchor(nextShanghaiDay)))
                .isEqualTo(Duration.ofHours(24));

        // 跨年、非闰年跨月与闰年跨月边界。
        assertThat(DemoSeed.targetAnchor(Instant.parse("2026-12-31T16:00:00Z")))
                .isEqualTo(Instant.parse("2026-12-31T15:00:00Z"));
        assertThat(DemoSeed.targetAnchor(Instant.parse("2027-02-28T16:00:00Z")))
                .isEqualTo(Instant.parse("2027-02-28T15:00:00Z"));
        assertThat(DemoSeed.targetAnchor(Instant.parse("2028-02-29T16:00:00Z")))
                .isEqualTo(Instant.parse("2028-02-29T15:00:00Z"));

        // 核验全部 360 笔订单落入完整 30 日窗口 [D-30, D) 且昨日、近 7 日、近 30 日均有有效数据且零未来时间。
        Instant now = Instant.parse("2026-12-24T01:00:00Z");
        Instant anchor = DemoSeed.targetAnchor(now);
        Instant todayStart = LocalDate.parse("2026-12-24").atStartOfDay(DemoSeed.BUSINESS_ZONE).toInstant();
        Instant yesterdayStart = LocalDate.parse("2026-12-23").atStartOfDay(DemoSeed.BUSINESS_ZONE).toInstant();
        Instant day30Start = LocalDate.parse("2026-11-24").atStartOfDay(DemoSeed.BUSINESS_ZONE).toInstant();
        assertThat(anchor).isBefore(todayStart);
        assertThat(anchor).isAfterOrEqualTo(yesterdayStart);
        Instant oldestOrder = anchor.minus(Duration.ofHours(359 * 2L));
        assertThat(oldestOrder).isAfterOrEqualTo(day30Start);
    }

    private static final String UNIT_DB = "shop_pilot_unit_test";

    @Test
    void dryRunPreviewsShiftWithoutAnyUpdateAndRollsBackTransaction() throws Exception {
        var harness = new MockRefreshHarness(Instant.parse("2026-11-01T15:00:00Z"));
        var clock = Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC);
        var seed = new DemoSeed(harness.db, clock);

        var result = seed.refresh(false, UNIT_DB);

        assertThat(result.applyRequested()).isFalse();
        assertThat(result.applied()).isFalse();
        assertThat(result.status()).isEqualTo(DemoSeed.RefreshStatus.WOULD_SHIFT);
        assertThat(result.businessDate()).isEqualTo(LocalDate.parse("2026-12-24"));
        assertThat(result.targetAnchor()).isEqualTo(Instant.parse("2026-12-23T15:00:00Z"));
        assertThat(result.shiftMillis()).isEqualTo(Duration.ofDays(52).toMillis());
        assertThat(result.updatedOrders()).isZero();
        assertThat(result.updatedRefunds()).isZero();
        assertThat(result.afterMaxOrderedAt()).isEqualTo(Instant.parse("2026-12-23T15:00:00Z"));
        verify(harness.db, never()).update(anyString(), any(), any(), any(), any(), any());
        verify(harness.db, never()).update(anyString(), any(), any(), any());
        verify(harness.connection).rollback();
        verify(harness.connection, never()).commit();
    }

    @Test
    void applyRefreshesAndNeverRollsBackwardWhenAlreadyFreshOrNewer() throws Exception {
        // 1) 已与目标锚点一致：同周期幂等返回 NOOP_UP_TO_DATE，不执行 UPDATE。
        var clock = Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC);
        var upToDate = new MockRefreshHarness(Instant.parse("2026-12-23T15:00:00Z"));
        var noop = new DemoSeed(upToDate.db, clock).refresh(true, UNIT_DB);
        assertThat(noop.status()).isEqualTo(DemoSeed.RefreshStatus.NOOP_UP_TO_DATE);
        assertThat(noop.applied()).isFalse();
        assertThat(noop.shiftMillis()).isZero();
        assertThat(noop.updatedOrders()).isZero();
        assertThat(noop.updatedRefunds()).isZero();
        verify(upToDate.db, never()).update(anyString(), any(), any(), any(), any(), any());

        // 2) 当日刚 seed 的新数据晚于昨日 23:00 锚点但不晚于当前时间：禁止向过去回拨，幂等返回 NOOP_UP_TO_DATE。
        var newer = new MockRefreshHarness(Instant.parse("2026-12-24T02:00:00Z"));
        var noBackward = new DemoSeed(newer.db, clock).refresh(true, UNIT_DB);
        assertThat(noBackward.status()).isEqualTo(DemoSeed.RefreshStatus.NOOP_UP_TO_DATE);
        assertThat(noBackward.applied()).isFalse();
        assertThat(noBackward.shiftMillis()).isZero();
        verify(newer.db, never()).update(anyString(), any(), any(), any(), any(), any());

        // 3) 过期数据执行 apply：更新 360 笔订单与 35 笔退款并提交事务。
        var stale = new MockRefreshHarness(Instant.parse("2026-11-20T15:00:00Z"));
        var shifted = new DemoSeed(stale.db, clock).refresh(true, UNIT_DB);
        assertThat(shifted.status()).isEqualTo(DemoSeed.RefreshStatus.SHIFTED);
        assertThat(shifted.applied()).isTrue();
        assertThat(shifted.updatedOrders()).isEqualTo(360);
        assertThat(shifted.updatedRefunds()).isEqualTo(35);
        assertThat(shifted.afterMaxOrderedAt()).isEqualTo(Instant.parse("2026-12-23T15:00:00Z"));
        verify(stale.connection).commit();
        assertThat(DemoSeed.formatRefreshSummary(shifted))
                .contains("mode=APPLY", "status=SHIFTED", "orders_updated=360", "refunds_updated=35")
                .doesNotContain("password");
    }

    @Test
    void enforcesExplicitExpectedDatabaseOnBothDryRunAndApply() throws Exception {
        var clock = Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC);

        // 1) 缺失、空白或带首尾空格的预期库名立即拒绝，零数据库写入。
        for (String missing : new String[]{null, "", "   ", " " + UNIT_DB + " "}) {
            var h = new MockRefreshHarness(Instant.parse("2026-11-20T15:00:00Z"));
            assertThatThrownBy(() -> new DemoSeed(h.db, clock).refresh(false, missing))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(DemoSeed.ENV_EXPECTED_DATABASE);
            assertThatThrownBy(() -> new DemoSeed(h.db, clock).refresh(true, missing))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(DemoSeed.ENV_EXPECTED_DATABASE);
            verify(h.db, never()).update(anyString(), any(), any(), any(), any(), any());
            verify(h.db, never()).update(anyString(), any(), any(), any());
        }

        // 2) 实际 DATABASE() 与预期库名不匹配时，dry-run 与 apply 均立即安全拒绝，零业务 UPDATE。
        for (boolean apply : new boolean[]{false, true}) {
            var wrong = new MockRefreshHarness(Instant.parse("2026-11-20T15:00:00Z"));
            assertThatThrownBy(() -> new DemoSeed(wrong.db, clock).refresh(apply, "shop_pilot_other_db"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("目标数据库与预期不匹配");
            verify(wrong.db, never()).update(anyString(), any(), any(), any(), any(), any());
            verify(wrong.db, never()).update(anyString(), any(), any(), any());
        }
    }

    @Test
    void rejectsFutureOrderAndFutureRefundBeforeNoopEarlyReturn() throws Exception {
        var clock = Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC);

        // 1) 异常未来订单（晚于当前时钟，即使 shiftMillis < 0 也不得返回 NOOP_UP_TO_DATE）。
        for (boolean apply : new boolean[]{false, true}) {
            var futureOrder = new MockRefreshHarness(Instant.parse("2026-12-24T07:00:00Z"));
            assertThatThrownBy(() -> new DemoSeed(futureOrder.db, clock).refresh(apply, UNIT_DB))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未来");
            verify(futureOrder.db, never()).update(anyString(), any(), any(), any(), any(), any());
            verify(futureOrder.db, never()).update(anyString(), any(), any(), any());
        }

        // 2) 异常未来退款（订单锚点已在目标锚点使得 shiftMillis == 0，但退款成功时间晚于当前时钟）。
        for (boolean apply : new boolean[]{false, true}) {
            var futureRefund = new MockRefreshHarness(Instant.parse("2026-12-23T15:00:00Z"));
            futureRefund.overrideFirstRefundSucceededAt = LocalDateTime.of(2026, 12, 24, 6, 30, 0);
            assertThatThrownBy(() -> new DemoSeed(futureRefund.db, clock).refresh(apply, UNIT_DB))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未来");
            verify(futureRefund.db, never()).update(anyString(), any(), any(), any(), any(), any());
            verify(futureRefund.db, never()).update(anyString(), any(), any(), any());
        }
    }

    @Test
    void rejectsNonUtcSessionActiveExecutionAndDataAnomalies() throws Exception {
        var clock = Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC);

        // 非 UTC 会话拒绝
        var badTz = new MockRefreshHarness(Instant.parse("2026-11-20T15:00:00Z"));
        badTz.sessionTz = "+08:00";
        assertThatThrownBy(() -> new DemoSeed(badTz.db, clock).refresh(true, UNIT_DB))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("UTC");

        // 存在活跃 RUNNING 执行拒绝
        var running = new MockRefreshHarness(Instant.parse("2026-11-20T15:00:00Z"));
        running.runningExecutions = 1;
        assertThatThrownBy(() -> new DemoSeed(running.db, clock).refresh(true, UNIT_DB))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("运行中");

        // 商家名称冲突拒绝
        var dupMerchant = new MockRefreshHarness(Instant.parse("2026-11-20T15:00:00Z"));
        dupMerchant.sameNameMerchants = 2;
        assertThatThrownBy(() -> new DemoSeed(dupMerchant.db, clock).refresh(true, UNIT_DB))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("同名商家");

        // 商品缺失/额外记录拒绝
        var badProducts = new MockRefreshHarness(Instant.parse("2026-11-20T15:00:00Z"));
        badProducts.extraProduct = true;
        assertThatThrownBy(() -> new DemoSeed(badProducts.db, clock).refresh(true, UNIT_DB))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("商品数量");
    }

    /** 构造轻量 Mockito JDBC 环境，用于无数据库场景验证事务与前置安全校验。 */
    private static final class MockRefreshHarness {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final JdbcTemplate db = mock(JdbcTemplate.class);
        String sessionTz = "+00:00";
        int sameNameMerchants = 1;
        int runningExecutions = 0;
        boolean extraProduct = false;
        LocalDateTime overrideFirstRefundSucceededAt = null;

        @SuppressWarnings("unchecked")
        MockRefreshHarness(Instant anchor) throws Exception {
            when(dataSource.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            when(db.getDataSource()).thenReturn(dataSource);
            when(db.queryForList(contains("demo_reservation"))).thenReturn(List.of());
            when(db.queryForObject(eq("SELECT DATABASE(), @@session.time_zone"), any(RowMapper.class)))
                    .thenAnswer(inv -> new String[]{"shop_pilot_unit_test", sessionTz});
            when(db.queryForObject(contains("SELECT COUNT(*) FROM merchant WHERE name=?"), eq(Integer.class), eq(DemoSeed.STORE)))
                    .thenAnswer(inv -> sameNameMerchants);
            when(db.queryForObject(contains("FROM agent_execution WHERE merchant_id=? AND status='RUNNING'"), eq(Integer.class), eq(10L)))
                    .thenAnswer(inv -> runningExecutions);

            when(db.query(contains("FROM merchant WHERE merchant_code='SHOPPILOT_DEMO'"), any(RowMapper.class)))
                    .thenAnswer(inv -> {
                        RowMapper<Object> mapper = inv.getArgument(1);
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getLong("id")).thenReturn(10L);
                        when(rs.getString("name")).thenReturn(DemoSeed.STORE);
                        when(rs.getString("status")).thenReturn("ACTIVE");
                        return List.of(mapper.mapRow(rs, 0));
                    });
            when(db.query(contains("FROM sys_user WHERE username='demo'"), any(RowMapper.class)))
                    .thenAnswer(inv -> {
                        RowMapper<Object> mapper = inv.getArgument(1);
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getLong("id")).thenReturn(20L);
                        when(rs.getObject("merchant_id")).thenReturn(10L);
                        when(rs.getString("role")).thenReturn("MERCHANT_ADMIN");
                        when(rs.getString("status")).thenReturn("ACTIVE");
                        return List.of(mapper.mapRow(rs, 0));
                    });
            when(db.query(contains("FROM product WHERE merchant_id=?"), any(RowMapper.class), eq(10L)))
                    .thenAnswer(inv -> {
                        RowMapper<Object> mapper = inv.getArgument(1);
                        List<Object> rows = new ArrayList<>();
                        int total = extraProduct ? 37 : 36;
                        for (int i = 0; i < total; i++) {
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getLong("id")).thenReturn(100L + i);
                            when(rs.getString("sku")).thenReturn(i < 36 ? "D" + (i / 6 + 1) + "-" + (i + 1) : "EXTRA-1");
                            rows.add(mapper.mapRow(rs, i));
                        }
                        return rows;
                    });
            when(db.query(contains("FROM orders WHERE merchant_id=?"), any(RowMapper.class), eq(10L)))
                    .thenAnswer(inv -> {
                        RowMapper<Object> mapper = inv.getArgument(1);
                        List<Object> rows = new ArrayList<>();
                        for (int n = 0; n < 360; n++) {
                            int k = n % 10;
                            LocalDateTime at = LocalDateTime.ofInstant(anchor.minus(Duration.ofHours(n * 2L)), ZoneOffset.UTC);
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getLong("id")).thenReturn(1000L + n);
                            when(rs.getString("order_no")).thenReturn("DEMO-" + n);
                            when(rs.getString("status")).thenReturn(switch (k) {
                                case 0 -> "CREATED";
                                case 1 -> "CANCELLED";
                                case 2 -> "PAID";
                                default -> "COMPLETED";
                            });
                            when(rs.getObject("ordered_at", LocalDateTime.class)).thenReturn(at);
                            when(rs.getObject("paid_at", LocalDateTime.class)).thenReturn(k >= 2 ? at.plusMinutes(1) : null);
                            when(rs.getObject("completed_at", LocalDateTime.class)).thenReturn(k >= 3 ? at.plusMinutes(20) : null);
                            when(rs.getObject("cancelled_at", LocalDateTime.class)).thenReturn(k == 1 ? at.plusMinutes(2) : null);
                            rows.add(mapper.mapRow(rs, n));
                        }
                        return rows;
                    });
            when(db.query(contains("FROM order_item WHERE merchant_id=?"), any(RowMapper.class), eq(10L)))
                    .thenAnswer(inv -> {
                        RowMapper<Object> mapper = inv.getArgument(1);
                        List<Object> rows = new ArrayList<>();
                        for (int n = 0; n < 360; n++) {
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getLong("order_id")).thenReturn(1000L + n);
                            when(rs.getInt("line_no")).thenReturn(1);
                            when(rs.getLong("product_id")).thenReturn(100L + (n / 10));
                            when(rs.getInt("quantity")).thenReturn(1);
                            rows.add(mapper.mapRow(rs, n));
                        }
                        return rows;
                    });
            when(db.query(contains("FROM refund WHERE merchant_id=?"), any(RowMapper.class), eq(10L)))
                    .thenAnswer(inv -> {
                        RowMapper<Object> mapper = inv.getArgument(1);
                        List<Object> rows = new ArrayList<>();
                        for (int i = 0; i < 35; i++) {
                            int n = i * 10 + 4;
                            LocalDateTime at = LocalDateTime.ofInstant(anchor.minus(Duration.ofHours(n * 2L)), ZoneOffset.UTC);
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getLong("id")).thenReturn(5000L + i);
                            when(rs.getLong("order_id")).thenReturn(1000L + n);
                            when(rs.getString("refund_no")).thenReturn("RF-" + n);
                            when(rs.getString("status")).thenReturn("SUCCEEDED");
                            when(rs.getObject("requested_at", LocalDateTime.class)).thenReturn(at.plusMinutes(25));
                            LocalDateTime succeeded = (i == 0 && overrideFirstRefundSucceededAt != null)
                                    ? overrideFirstRefundSucceededAt : at.plusMinutes(30);
                            when(rs.getObject("succeeded_at", LocalDateTime.class)).thenReturn(succeeded);
                            rows.add(mapper.mapRow(rs, i));
                        }
                        return rows;
                    });
            when(db.update(contains("UPDATE orders"), anyLong(), anyLong(), anyLong(), anyLong(), eq(10L)))
                    .thenReturn(360);
            when(db.update(contains("UPDATE refund"), anyLong(), anyLong(), eq(10L)))
                    .thenReturn(35);
            when(db.queryForObject(contains("SELECT MAX(ordered_at)"), any(RowMapper.class), eq(10L)))
                    .thenAnswer(inv -> {
                        RowMapper<Object> mapper = inv.getArgument(1);
                        LocalDateTime shiftedAnchor = LocalDateTime.ofInstant(Instant.parse("2026-12-23T15:00:00Z"), ZoneOffset.UTC);
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getObject(1, LocalDateTime.class)).thenReturn(shiftedAnchor);
                        when(rs.getObject(2, LocalDateTime.class)).thenReturn(shiftedAnchor.minusHours(4).plusMinutes(1));
                        when(rs.getObject(3, LocalDateTime.class)).thenReturn(shiftedAnchor.minusHours(6).plusMinutes(20));
                        when(rs.getObject(4, LocalDateTime.class)).thenReturn(shiftedAnchor.minusHours(2).plusMinutes(2));
                        return mapper.mapRow(rs, 0);
                    });
            when(db.queryForObject(contains("SELECT MAX(requested_at)"), any(RowMapper.class), eq(10L)))
                    .thenAnswer(inv -> {
                        RowMapper<Object> mapper = inv.getArgument(1);
                        LocalDateTime shiftedAnchor = LocalDateTime.ofInstant(Instant.parse("2026-12-23T15:00:00Z"), ZoneOffset.UTC);
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getObject(1, LocalDateTime.class)).thenReturn(shiftedAnchor.minusHours(8).plusMinutes(25));
                        when(rs.getObject(2, LocalDateTime.class)).thenReturn(shiftedAnchor.minusHours(8).plusMinutes(30));
                        return mapper.mapRow(rs, 0);
                    });
        }
    }
}
