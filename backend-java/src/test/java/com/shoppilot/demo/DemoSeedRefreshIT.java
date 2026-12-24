package com.shoppilot.demo;

import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.mapper.AnalyticsMapper;
import com.shoppilot.backend.service.AnalyticsService;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 仅限一次性隔离 MySQL 8 实例（V001–V006 + demo_test_guard），完整验收任务 A 的 14 项刷新场景。
 */
class DemoSeedRefreshIT {

    @Test
    void verifiesAllFourteenDateRefreshScenariosOnRealMySql8() throws Exception {
        int port = Integer.getInteger("demo.test.port", 0);
        assertThat(port).isBetween(49152, 65535);
        var marker = UUID.fromString(System.getProperty("demo.test.marker"));
        String dbName = System.getProperty("demo.test.db", "shop_pilot_auth_test");
        String dbUser = System.getProperty("demo.test.user", "root");
        String dbPass = System.getProperty("demo.test.password", "");
        var source = new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:" + port + "/" + dbName
                        + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
                dbUser, dbPass);
        var db = new JdbcTemplate(source);
        assertThat(db.queryForObject("SELECT marker FROM demo_test_guard", String.class)).isEqualTo(marker.toString());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM merchant", Integer.class)).isZero();

        // 准备普通商家对照组数据（后续必须 100% 不受影响）。
        db.update("INSERT INTO merchant (merchant_code,name,status) VALUES ('NORMAL_MERCHANT','普通测试店','ACTIVE')");
        long normalMerchant = db.queryForObject("SELECT id FROM merchant WHERE merchant_code='NORMAL_MERCHANT'", Long.class);
        db.update("INSERT INTO product (merchant_id,sku,name,price,status) VALUES (?,'N-1','普通商品',99.50,'ON_SALE')", normalMerchant);
        long normalProduct = db.queryForObject("SELECT id FROM product WHERE merchant_id=?", Long.class, normalMerchant);
        LocalDateTime normalOrderTime = LocalDateTime.of(2026, 10, 1, 10, 0, 0);
        db.update("""
                INSERT INTO orders (merchant_id,order_no,status,order_amount,paid_amount,ordered_at,paid_at,completed_at)
                VALUES (?,'NORM-1','COMPLETED',99.50,99.50,?,?,?)
                """, normalMerchant, normalOrderTime, normalOrderTime.plusMinutes(1), normalOrderTime.plusMinutes(10));
        long normalOrder = db.queryForObject("SELECT id FROM orders WHERE merchant_id=?", Long.class, normalMerchant);
        db.update("INSERT INTO order_item (merchant_id,order_id,line_no,product_id,product_name,unit_price,quantity,line_amount) VALUES (?,?,1,?,'普通商品',99.50,1,99.50)",
                normalMerchant, normalOrder, normalProduct);
        db.update("INSERT INTO refund (merchant_id,order_id,refund_no,status,amount,reason,requested_at,succeeded_at) VALUES (?,?,'NRF-1','SUCCEEDED',99.50,'普通退款',?,?)",
                normalMerchant, normalOrder, normalOrderTime.plusMinutes(20), normalOrderTime.plusMinutes(30));

        // 场景 1：初始 seed（模拟 2026-11-05 历史时间），并验证原 seed 重复执行不刷新日期。
        Clock seedClock = Clock.fixed(Instant.parse("2026-11-05T10:00:00Z"), ZoneOffset.UTC);
        String password = "Demo-" + UUID.randomUUID();
        var owner = new DemoSeed(db, seedClock).seed(password);
        long m = owner.merchant();
        long u = owner.user();
        LocalDateTime seededMaxOrdered = db.queryForObject("SELECT MAX(ordered_at) FROM orders WHERE merchant_id=?", LocalDateTime.class, m);
        assertThat(seededMaxOrdered).isEqualTo(LocalDateTime.of(2026, 11, 5, 9, 0, 0));
        // 即使时钟推进 45 天，重复调用 seed 仍不刷新日期！
        Clock dayDec24 = Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC);
        assertThat(new DemoSeed(db, dayDec24).seed(password)).isEqualTo(owner);
        assertThat(db.queryForObject("SELECT MAX(ordered_at) FROM orders WHERE merchant_id=?", LocalDateTime.class, m))
                .isEqualTo(seededMaxOrdered);

        // 写入 V005 demo_reservation 和 V006 agent_model_dispatch 记录，验证刷新绝不触碰。
        long firstExec = db.queryForObject("SELECT MIN(id) FROM agent_execution WHERE merchant_id=?", Long.class, m);
        db.update("INSERT INTO demo_reservation (execution_id,merchant_id,user_id,day_cn,chat_calls,tool_calls,cost_fen) VALUES (?,?,?,'2026-12-24',4,2,29)",
                firstExec, m, u);
        db.update("""
                INSERT INTO agent_model_dispatch (execution_id,call_seq,stage,claim_token,dispatch_status,
                    transport_dispatched,transport_dispatch_seq,usage_verified,billing_unknown,
                    prompt_tokens,completion_tokens,claimed_at,updated_at)
                VALUES (?,1,'AGENT','tok-1','USAGE_VERIFIED',1,1,1,0,120,40,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, firstExec);
        String reservationDigestBefore = snapshotReservations(db);
        String dispatchDigestBefore = snapshotDispatches(db);
        String businessInvariantsBefore = snapshotBusinessInvariants(db, m);
        String relativeIntervalsBefore = snapshotRelativeIntervals(db, m);
        var orderUpdatedAtBefore = db.queryForList("SELECT id, updated_at FROM orders WHERE merchant_id=? ORDER BY id", m);
        var orderCreatedAtBefore = db.queryForList("SELECT id, created_at FROM orders WHERE merchant_id=? ORDER BY id", m);

        // P1-01：缺失预期库名或目标库名不匹配时，dry-run 与 apply 均立即安全拒绝且零写入。
        assertThatThrownBy(() -> new DemoSeed(db, dayDec24).refresh(false, ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DemoSeed.ENV_EXPECTED_DATABASE);
        assertThatThrownBy(() -> new DemoSeed(db, dayDec24).refresh(true, "wrong_database_name"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("目标数据库与预期不匹配");
        assertThat(db.queryForObject("SELECT MAX(ordered_at) FROM orders WHERE merchant_id=?", LocalDateTime.class, m))
                .isEqualTo(seededMaxOrdered);
        assertThat(db.queryForList("SELECT id, updated_at FROM orders WHERE merchant_id=? ORDER BY id", m))
                .isEqualTo(orderUpdatedAtBefore);

        // 场景 3：Dry-run 不产生任何数据库变更（含 updated_at 不变）。
        var dry = new DemoSeed(db, dayDec24).refresh(false, dbName);
        assertThat(dry.status()).isEqualTo(DemoSeed.RefreshStatus.WOULD_SHIFT);
        assertThat(dry.applied()).isFalse();
        assertThat(dry.updatedOrders()).isZero();
        assertThat(dry.updatedRefunds()).isZero();
        assertThat(db.queryForObject("SELECT MAX(ordered_at) FROM orders WHERE merchant_id=?", LocalDateTime.class, m))
                .isEqualTo(seededMaxOrdered);
        assertThat(db.queryForList("SELECT id, updated_at FROM orders WHERE merchant_id=? ORDER BY id", m))
                .isEqualTo(orderUpdatedAtBefore);

        // 场景 12：中途异常完整回滚（模拟 orders 与 refund 更新完成后提交前抛出异常）。
        assertThatThrownBy(() -> new DemoSeed(db, dayDec24, () -> {
            throw new IllegalStateException("模拟提交前故障");
        }).refresh(true, dbName))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("模拟提交前故障");
        assertThat(db.queryForObject("SELECT MAX(ordered_at) FROM orders WHERE merchant_id=?", LocalDateTime.class, m))
                .isEqualTo(seededMaxOrdered);
        assertThat(snapshotRelativeIntervals(db, m)).isEqualTo(relativeIntervalsBefore);

        // 场景 2、7、8、13：并发 apply 刷新过期数据 —— 仅一个线程实际平移，另一个线程幂等 NOOP，不重复平移。
        var pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<DemoSeed.RefreshResult> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return new DemoSeed(db, dayDec24).refresh(true, dbName);
            });
            Future<DemoSeed.RefreshResult> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return new DemoSeed(db, dayDec24).refresh(true, dbName);
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);
            assertThat(List.of(r1.status(), r2.status()))
                    .containsExactlyInAnyOrder(DemoSeed.RefreshStatus.SHIFTED, DemoSeed.RefreshStatus.NOOP_UP_TO_DATE);
        } finally {
            pool.shutdownNow();
        }
        Instant dec24Anchor = Instant.parse("2026-12-23T15:00:00Z");
        assertThat(db.queryForObject("SELECT MAX(ordered_at) FROM orders WHERE merchant_id=?", LocalDateTime.class, m))
                .isEqualTo(LocalDateTime.ofInstant(dec24Anchor, ZoneOffset.UTC));

        // 场景 4：同一上海自然日不同时刻连续 apply 无重复平移。
        Clock dayDec24Late = Clock.fixed(Instant.parse("2026-12-24T15:59:59Z"), ZoneOffset.UTC);
        var repeatSameDay = new DemoSeed(db, dayDec24Late).refresh(true, dbName);
        assertThat(repeatSameDay.status()).isEqualTo(DemoSeed.RefreshStatus.NOOP_UP_TO_DATE);
        assertThat(repeatSameDay.applied()).isFalse();
        assertThat(repeatSameDay.shiftMillis()).isZero();

        // 场景 6：UTC 与上海自然日边界（2026-12-24T16:00:00Z = 2026-12-25 00:00:00 Asia/Shanghai）。
        Clock dayDec25ShanghaiStart = Clock.fixed(Instant.parse("2026-12-24T16:00:00Z"), ZoneOffset.UTC);
        var crossedDay = new DemoSeed(db, dayDec25ShanghaiStart).refresh(true, dbName);
        assertThat(crossedDay.status()).isEqualTo(DemoSeed.RefreshStatus.SHIFTED);
        assertThat(crossedDay.businessDate()).isEqualTo(LocalDate.parse("2026-12-25"));
        assertThat(crossedDay.shiftMillis()).isEqualTo(Duration.ofHours(24).toMillis());
        assertThat(crossedDay.afterMaxOrderedAt()).isEqualTo(Instant.parse("2026-12-24T15:00:00Z"));

        // 场景 5：跨月 / 跨年刷新（2027-01-01 00:30:00 Asia/Shanghai = 2026-12-31T16:30:00Z）。
        Clock crossYear = Clock.fixed(Instant.parse("2026-12-31T16:30:00Z"), ZoneOffset.UTC);
        var yearShifted = new DemoSeed(db, crossYear).refresh(true, dbName);
        assertThat(yearShifted.status()).isEqualTo(DemoSeed.RefreshStatus.SHIFTED);
        assertThat(yearShifted.businessDate()).isEqualTo(LocalDate.parse("2027-01-01"));
        assertThat(yearShifted.afterMaxOrderedAt()).isEqualTo(Instant.parse("2026-12-31T15:00:00Z"));

        // 场景 7 & 8：相对时间顺序、NULL 语义、金额/数量/状态/ID/明细/created_at 全部不变。
        assertThat(snapshotRelativeIntervals(db, m)).isEqualTo(relativeIntervalsBefore);
        assertThat(snapshotBusinessInvariants(db, m)).isEqualTo(businessInvariantsBefore);
        assertThat(db.queryForList("SELECT id, created_at FROM orders WHERE merchant_id=? ORDER BY id", m))
                .isEqualTo(orderCreatedAtBefore);

        // 场景 9：使用真实 AnalyticsService 核验刷新后昨日、近 7 天、近 30 天均有有效销售与退款统计。
        AnalyticsService analytics = createAnalyticsService(source);
        var default7d = analytics.salesSummary(m, StatisticsQuery.parse(null, null, "Asia/Shanghai", crossYear));
        assertThat(default7d.hasData()).isTrue();
        assertThat(new BigDecimal(default7d.salesAmount())).isPositive();
        assertThat(Long.parseLong(default7d.paidOrderCount())).isPositive();

        var yesterdayQ = StatisticsQuery.parse("2026-12-30T16:00:00.000Z", "2026-12-31T16:00:00.000Z", "Asia/Shanghai", crossYear);
        var yesterdaySales = analytics.salesSummary(m, yesterdayQ);
        var yesterdayRefunds = analytics.refundSummary(m, yesterdayQ);
        assertThat(yesterdaySales.hasData()).isTrue();
        assertThat(Long.parseLong(yesterdaySales.paidOrderCount())).isGreaterThanOrEqualTo(8L);
        assertThat(yesterdayRefunds.hasData()).isTrue();
        assertThat(Long.parseLong(yesterdayRefunds.refundCount())).isGreaterThanOrEqualTo(1L);

        var last30dQ = StatisticsQuery.parse("2026-12-01T16:00:00.000Z", "2026-12-31T16:00:00.000Z", "Asia/Shanghai", crossYear);
        var sales30d = analytics.salesSummary(m, last30dQ);
        var refunds30d = analytics.refundSummary(m, last30dQ);
        assertThat(sales30d.hasData()).isTrue();
        assertThat(Long.parseLong(sales30d.paidOrderCount())).isEqualTo(288L);
        assertThat(Long.parseLong(refunds30d.refundCount())).isEqualTo(35L);

        // 场景 10：普通商家数据完全不受影响。
        assertThat(db.queryForObject("SELECT ordered_at FROM orders WHERE merchant_id=? AND order_no='NORM-1'", LocalDateTime.class, normalMerchant))
                .isEqualTo(normalOrderTime);
        assertThat(db.queryForObject("SELECT requested_at FROM refund WHERE merchant_id=? AND refund_no='NRF-1'", LocalDateTime.class, normalMerchant))
                .isEqualTo(normalOrderTime.plusMinutes(20));

        // 场景 11：V005 demo_reservation 和 V006 agent_model_dispatch 以及对话/执行/消息记录完全不受影响。
        assertThat(snapshotReservations(db)).isEqualTo(reservationDigestBefore);
        assertThat(snapshotDispatches(db)).isEqualTo(dispatchDigestBefore);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id=?", Integer.class, m)).isEqualTo(6);

        // 场景 14 & P1-02：存在活跃 RUNNING 执行、异常未来事件或非法身份时安全拒绝，且保留合法新鲜数据 NOOP。
        // 合法新鲜数据 NOOP：时钟处于 2026-12-31T15:30:00Z（上海当日 2026-12-31，锚点为 2026-12-30T15:00:00Z），
        // 现有最新订单在 2026-12-31T15:00:00Z（晚于锚点但不晚于当前时钟），应合法返回 NOOP 且不回拨。
        Clock freshClock = Clock.fixed(Instant.parse("2026-12-31T15:30:00Z"), ZoneOffset.UTC);
        var freshNoop = new DemoSeed(db, freshClock).refresh(true, dbName);
        assertThat(freshNoop.status()).isEqualTo(DemoSeed.RefreshStatus.NOOP_UP_TO_DATE);
        assertThat(freshNoop.applied()).isFalse();

        // 未来订单安全拒绝：时钟早于现有最新订单 2026-12-31T15:00:00Z（shiftMillis < 0），不得返回 NOOP。
        Clock beforeLatestOrder = Clock.fixed(Instant.parse("2026-12-31T14:00:00Z"), ZoneOffset.UTC);
        assertThatThrownBy(() -> new DemoSeed(db, beforeLatestOrder).refresh(false, dbName))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未来");
        assertThatThrownBy(() -> new DemoSeed(db, beforeLatestOrder).refresh(true, dbName))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未来");

        // 未来退款事件安全拒绝：即使订单锚点与当前目标锚点完全一致（shiftMillis == 0），未来退款仍必须拒绝。
        LocalDateTime origRfSucceeded = db.queryForObject(
                "SELECT succeeded_at FROM refund WHERE merchant_id=? AND refund_no='RF-4'", LocalDateTime.class, m);
        db.update("UPDATE refund SET succeeded_at=? WHERE merchant_id=? AND refund_no='RF-4'",
                LocalDateTime.of(2026, 12, 31, 17, 0, 0), m);
        try {
            assertThatThrownBy(() -> new DemoSeed(db, crossYear).refresh(true, dbName))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未来");
        } finally {
            db.update("UPDATE refund SET succeeded_at=? WHERE merchant_id=? AND refund_no='RF-4'", origRfSucceeded, m);
        }

        Clock dayJan2 = Clock.fixed(Instant.parse("2027-01-02T04:00:00Z"), ZoneOffset.UTC);
        long convId = db.queryForObject("SELECT MIN(id) FROM conversation WHERE merchant_id=?", Long.class, m);
        db.update("""
                INSERT INTO agent_execution (merchant_id,user_id,conversation_id,client_request_id,request_id,status,
                    started_at,deadline_at,execution_source)
                VALUES (?,?,?,'running-check',?,'RUNNING',UTC_TIMESTAMP(3),TIMESTAMPADD(SECOND,45,UTC_TIMESTAMP(3)),'CHAT_API')
                """, m, u, convId, UUID.randomUUID().toString());
        assertThatThrownBy(() -> new DemoSeed(db, dayJan2).refresh(true, dbName))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("运行中");
        db.update("DELETE FROM agent_execution WHERE client_request_id='running-check'");

        // 停用 demo 用户时安全拒绝。
        db.update("UPDATE sys_user SET status='DISABLED' WHERE id=?", u);
        assertThatThrownBy(() -> new DemoSeed(db, dayJan2).refresh(true, dbName))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("demo 用户");
        db.update("UPDATE sys_user SET status='ACTIVE' WHERE id=?", u);

        // 额外订单污染时安全拒绝。
        db.update("INSERT INTO orders (merchant_id,order_no,status,order_amount,ordered_at) VALUES (?,'EXTRA-999','CREATED',1.00,UTC_TIMESTAMP(3))", m);
        assertThatThrownBy(() -> new DemoSeed(db, dayJan2).refresh(true, dbName))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("订单数量");
        db.update("DELETE FROM orders WHERE merchant_id=? AND order_no='EXTRA-999'", m);
    }

    private static AnalyticsService createAnalyticsService(DriverManagerDataSource source) throws Exception {
        var config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(AnalyticsMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        var sql = new SqlSessionTemplate(factory.getObject());
        return new AnalyticsService(sql.getMapper(AnalyticsMapper.class), new DataSourceTransactionManager(source));
    }

    private static String snapshotBusinessInvariants(JdbcTemplate db, long merchantId) {
        List<Map<String, Object>> products = db.queryForList(
                "SELECT id, sku, name, price, status FROM product WHERE merchant_id=? ORDER BY id", merchantId);
        List<Map<String, Object>> orders = db.queryForList(
                "SELECT id, order_no, status, order_amount, paid_amount, (paid_at IS NULL) AS p_null, "
                        + "(completed_at IS NULL) AS c_null, (cancelled_at IS NULL) AS x_null "
                        + "FROM orders WHERE merchant_id=? ORDER BY id", merchantId);
        List<Map<String, Object>> items = db.queryForList(
                "SELECT id, order_id, line_no, product_id, product_name, unit_price, quantity, line_amount "
                        + "FROM order_item WHERE merchant_id=? ORDER BY id", merchantId);
        List<Map<String, Object>> refunds = db.queryForList(
                "SELECT id, order_id, refund_no, status, amount, reason, (succeeded_at IS NULL) AS s_null "
                        + "FROM refund WHERE merchant_id=? ORDER BY id", merchantId);
        return products + "|" + orders + "|" + items + "|" + refunds;
    }

    private static String snapshotRelativeIntervals(JdbcTemplate db, long merchantId) {
        List<Map<String, Object>> orders = db.queryForList("""
                SELECT o.order_no,
                       TIMESTAMPDIFF(MICROSECOND, o.ordered_at, a.ordered_at) AS gap_from_anchor,
                       TIMESTAMPDIFF(MICROSECOND, o.ordered_at, o.paid_at) AS paid_offset,
                       TIMESTAMPDIFF(MICROSECOND, o.ordered_at, o.completed_at) AS comp_offset,
                       TIMESTAMPDIFF(MICROSECOND, o.ordered_at, o.cancelled_at) AS cancel_offset
                FROM orders o
                JOIN orders a ON a.merchant_id = o.merchant_id AND a.order_no = 'DEMO-0'
                WHERE o.merchant_id = ?
                ORDER BY o.id
                """, merchantId);
        List<Map<String, Object>> refunds = db.queryForList("""
                SELECT r.refund_no,
                       TIMESTAMPDIFF(MICROSECOND, o.ordered_at, r.requested_at) AS req_offset,
                       TIMESTAMPDIFF(MICROSECOND, r.requested_at, r.succeeded_at) AS succ_offset
                FROM refund r
                JOIN orders o ON o.id = r.order_id AND o.merchant_id = r.merchant_id
                WHERE r.merchant_id = ?
                ORDER BY r.id
                """, merchantId);
        return orders + "|" + refunds;
    }

    private static String snapshotReservations(JdbcTemplate db) {
        return db.queryForList(
                "SELECT execution_id, merchant_id, user_id, day_cn, chat_calls, tool_calls, cost_fen "
                        + "FROM demo_reservation ORDER BY execution_id").toString();
    }

    private static String snapshotDispatches(JdbcTemplate db) {
        return db.queryForList(
                "SELECT id, execution_id, call_seq, stage, claim_token, dispatch_status, "
                        + "transport_dispatched, transport_dispatch_seq, usage_verified, billing_unknown, "
                        + "prompt_tokens, completion_tokens, claimed_at, updated_at "
                        + "FROM agent_model_dispatch ORDER BY id").toString();
    }
}
