package com.shoppilot.demo;

import com.shoppilot.backend.BackendJavaApplication;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.dto.LoginRequest;
import com.shoppilot.backend.service.AuthService;
import com.shoppilot.backend.service.KnowledgeDocuments;
import com.shoppilot.backend.service.LoginSessionService;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class DemoSeed {
    static final String STORE = "拾味轻食 · Demo 店";
    static final String ENV_EXPECTED_DATABASE = "DEMO_EXPECTED_DATABASE";
    static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    static final int EXPECTED_PRODUCT_COUNT = 36;
    static final int EXPECTED_ORDER_COUNT = 360;
    static final int EXPECTED_ORDER_ITEM_COUNT = 360;
    static final int EXPECTED_REFUND_COUNT = 35;
    static final List<String> MENUS = List.of("沙拉", "轻食碗", "三明治", "汤品", "果茶", "小食");
    static final List<String> DOCS = List.of(
            "退货规则：本店未拆封的常温包装食品支持签收后七天内退货。现制餐品有质量问题请当天联系门店。",
            "营业时间：本店周一至周日每天 09:00 开始营业，晚上 20:00 停止接单。节假日以门店公告为准。",
            "配送范围：本店支持门店周边三公里配送，满三十元免配送费，未满收取五元配送费。",
            "自提规则：下单时请选择到店自提，餐品制作完成后凭取餐号在前台领取，建议三十分钟内到店。",
            "过敏原提示：部分餐品含坚果、牛奶、鸡蛋或小麦。共用操作台存在交叉接触风险，请提前咨询。",
            "发票说明：订单完成后三十天内可申请电子普通发票，请核对抬头及订单实付金额。");

    record Owner(long merchant, long user) {}

    enum RefreshStatus {
        NOOP_UP_TO_DATE,
        WOULD_SHIFT,
        SHIFTED
    }

    record RefreshResult(
            String database,
            Owner owner,
            boolean applyRequested,
            boolean applied,
            RefreshStatus status,
            LocalDate businessDate,
            Instant targetAnchor,
            long shiftMillis,
            Instant beforeMinOrderedAt,
            Instant beforeMaxOrderedAt,
            Instant afterMinOrderedAt,
            Instant afterMaxOrderedAt,
            Instant beforeMinRefundAt,
            Instant beforeMaxRefundAt,
            Instant afterMinRefundAt,
            Instant afterMaxRefundAt,
            int updatedOrders,
            int updatedRefunds) {}

    private final JdbcTemplate db;
    private final Clock clock;
    private final Runnable beforeRefreshCommitHook;

    DemoSeed(JdbcTemplate db) {
        this(db, Clock.systemUTC(), () -> {});
    }

    DemoSeed(JdbcTemplate db, Clock clock) {
        this(db, clock, () -> {});
    }

    DemoSeed(JdbcTemplate db, Clock clock, Runnable beforeRefreshCommitHook) {
        this.db = Objects.requireNonNull(db);
        this.clock = Objects.requireNonNull(clock);
        this.beforeRefreshCommitHook = Objects.requireNonNull(beforeRefreshCommitHook);
    }

    public static void main(String[] args) {
        try {
            if (args.length >= 1 && "refresh".equals(args[0])) {
                boolean apply = parseRefreshApply(args);
                String expectedDatabase = requireExpectedDatabase(System.getenv(ENV_EXPECTED_DATABASE));
                var result = new DemoSeed(new JdbcTemplate(envDataSource())).refresh(apply, expectedDatabase);
                System.out.println(formatRefreshSummary(result));
                return;
            }
            if (args.length != 1 || !List.of("seed", "index").contains(args[0]) || System.console() == null)
                throw new IllegalArgumentException();
            var chars = System.console().readPassword("Demo 账号密码：");
            try {
                var password = new String(chars);
                if (password.isBlank() || password.length() < 12 || password.getBytes(StandardCharsets.UTF_8).length > 72)
                    throw new IllegalArgumentException();
                if ("index".equals(args[0])) {
                    index(password);
                } else {
                    var owner = new DemoSeed(new JdbcTemplate(envDataSource())).seed(password);
                    System.out.printf("Demo merchant_id=%d user_id=%d%n", owner.merchant(), owner.user());
                }
            } finally { Arrays.fill(chars, '\0'); }
        } catch (Exception failure) {
            if (args.length >= 1 && "refresh".equals(args[0])) {
                System.err.println("演示数据日期刷新失败：" + safeFailureMessage(failure));
            } else {
                System.err.println("演示初始化失败。请核对目标库、账号冲突、迁移和索引状态。");
            }
            System.exit(1);
        }
    }

    // 解析 refresh 命令参数：默认只读预览（--dry-run），仅显式 --apply 才写入。
    static boolean parseRefreshApply(String[] args) {
        if (args == null || args.length == 0 || !"refresh".equals(args[0])) {
            throw new IllegalArgumentException("仅支持 refresh 子命令");
        }
        if (args.length == 1) {
            return false;
        }
        if (args.length == 2) {
            if ("--dry-run".equals(args[1])) return false;
            if ("--apply".equals(args[1])) return true;
        }
        throw new IllegalArgumentException("refresh 仅允许无参数、--dry-run 或 --apply");
    }

    // 要求显式提供独立的预期数据库名称（不允许从 JDBC URL 隐式提取），缺失或含首尾空白直接拒绝。
    static String requireExpectedDatabase(String raw) {
        if (raw == null || raw.isBlank() || !raw.equals(raw.trim())) {
            throw new IllegalArgumentException("必须通过独立环境变量 " + ENV_EXPECTED_DATABASE + " 显式指定有效的预期目标数据库名称");
        }
        return raw;
    }

    // 固定刷新锚点：按上海自然日当天零点回退 1 小时（昨日 23:00:00 Asia/Shanghai = 昨日 15:00:00 UTC）。
    // 同一上海自然日内完全固定，不依赖单次执行毫秒时间，保证昨日/近 7 天/近 30 天均有完整样本且零未来时间。
    static Instant targetAnchor(Instant now) {
        LocalDate businessToday = now.atZone(BUSINESS_ZONE).toLocalDate();
        return businessToday.atStartOfDay(BUSINESS_ZONE).toInstant().minus(Duration.ofHours(1));
    }

    private static DriverManagerDataSource envDataSource() {
        String url = System.getenv("DEMO_JDBC_URL");
        String user = System.getenv("DEMO_DB_USER");
        String password = System.getenv("DEMO_DB_PASSWORD");
        if (url == null || url.isBlank() || user == null || user.isBlank() || password == null) {
            throw new IllegalArgumentException("缺少受保护数据源环境变量 DEMO_JDBC_URL / DEMO_DB_USER / DEMO_DB_PASSWORD");
        }
        return new DriverManagerDataSource(url, user, password);
    }

    private static String safeFailureMessage(Exception failure) {
        if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException) {
            return failure.getMessage() == null || failure.getMessage().isBlank() ? "参数或前置安全校验未通过" : failure.getMessage();
        }
        return "请核对目标库连接、UTC 会话、账号身份、合成数据完整性与活跃执行状态。";
    }

    static String formatRefreshSummary(RefreshResult r) {
        return String.format(
                "Demo refresh mode=%s status=%s db=%s merchant_id=%d user_id=%d business_date=%s target_anchor=%s "
                        + "shift_ms=%d orders_updated=%d refunds_updated=%d "
                        + "ordered_at=[%s..%s]->[%s..%s] refund_at=[%s..%s]->[%s..%s]",
                r.applyRequested() ? "APPLY" : "DRY_RUN",
                r.status(),
                r.database(),
                r.owner().merchant(),
                r.owner().user(),
                r.businessDate(),
                r.targetAnchor(),
                r.shiftMillis(),
                r.updatedOrders(),
                r.updatedRefunds(),
                r.beforeMinOrderedAt(),
                r.beforeMaxOrderedAt(),
                r.afterMinOrderedAt(),
                r.afterMaxOrderedAt(),
                r.beforeMinRefundAt(),
                r.beforeMaxRefundAt(),
                r.afterMinRefundAt(),
                r.afterMaxRefundAt());
    }

    Owner seed(String password) {
        var bcrypt = new BCryptPasswordEncoder(12);
        return new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).execute(tx -> {
            db.execute("SET time_zone = '+00:00'");
            db.queryForList("SELECT execution_id FROM demo_reservation LIMIT 0");
            var merchants = db.queryForList("SELECT id FROM merchant WHERE merchant_code='SHOPPILOT_DEMO' FOR UPDATE", Long.class);
            var users = db.queryForList("SELECT id FROM sys_user WHERE username='demo' FOR UPDATE", Long.class);
            if (!merchants.isEmpty() || !users.isEmpty()) {
                var owner = owner();
                if (!bcrypt.matches(password, db.queryForObject("SELECT password_hash FROM sys_user WHERE merchant_id=? AND id=?",
                        String.class, owner.merchant(), owner.user()))) throw new IllegalStateException();
                return owner;
            }
            db.update("INSERT INTO merchant (merchant_code,name,status) VALUES ('SHOPPILOT_DEMO',?,'ACTIVE')", STORE);
            long merchant = lastId();
            db.update("INSERT INTO sys_user (merchant_id,username,password_hash,display_name,role,status) VALUES (?,'demo',?,'演示访客','MERCHANT_ADMIN','ACTIVE')",
                    merchant, bcrypt.encode(password));
            var owner = new Owner(merchant, lastId());
            populate(owner, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).minusHours(1).withNano(0));
            return owner;
        });
    }

    /**
     * 安全平移 Demo 合成订单与退款的业务时间字段（ordered_at/paid_at/completed_at/cancelled_at/requested_at/succeeded_at）。
     * 必须由调用方独立传入预期目标数据库名称，干跑与写入均执行精确比对；dry-run 强制回滚且不执行任何 UPDATE。
     * 严禁改动金额、状态、主键、商品、普通商家、demo_reservation、agent_model_dispatch、执行/对话/消息或知识文档。
     */
    RefreshResult refresh(boolean apply, String expectedDatabase) {
        String expected = requireExpectedDatabase(expectedDatabase);
        return new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).execute(tx -> {
            if (!apply) {
                // 只读预览强制标记回滚，作为纵深防御确保绝不提交任何写操作。
                tx.setRollbackOnly();
            }
            db.execute("SET time_zone = '+00:00'");
            var env = db.queryForObject("SELECT DATABASE(), @@session.time_zone",
                    (rs, i) -> new String[]{rs.getString(1), rs.getString(2)});
            if (env == null || env[0] == null || env[0].isBlank()) {
                throw new IllegalStateException("无法确认当前目标数据库");
            }
            String database = env[0];
            if (!expected.equals(database)) {
                throw new IllegalStateException("实际连接目标数据库与预期不匹配：actual=" + database + ", expected=" + expected);
            }
            String sessionTz = env[1];
            if (!"+00:00".equals(sessionTz) && !"UTC".equalsIgnoreCase(sessionTz)) {
                throw new IllegalStateException("数据库会话时区非 UTC：" + sessionTz);
            }
            // 核验 V005 预留表存在，确保运行在受控 Demo 架构库上。
            db.queryForList("SELECT execution_id FROM demo_reservation LIMIT 0");

            // 复用 DemoPolicy 的商家行锁顺序，避免刷新期间并发刷新或新执行准入产生竞态。
            String lockClause = apply ? " FOR UPDATE" : " FOR SHARE";
            var merchants = db.query(
                    "SELECT id, name, status FROM merchant WHERE merchant_code='SHOPPILOT_DEMO'" + lockClause,
                    (rs, i) -> new MerchantRow(rs.getLong("id"), rs.getString("name"), rs.getString("status")));
            if (merchants.size() != 1) {
                throw new IllegalStateException("SHOPPILOT_DEMO 商家缺失或存在冲突");
            }
            var merchantRow = merchants.get(0);
            if (!STORE.equals(merchantRow.name()) || !"ACTIVE".equals(merchantRow.status())) {
                throw new IllegalStateException("SHOPPILOT_DEMO 商家名称或状态不符合预期");
            }
            Integer sameNameCount = db.queryForObject("SELECT COUNT(*) FROM merchant WHERE name=?" + lockClause,
                    Integer.class, STORE);
            if (sameNameCount == null || sameNameCount != 1) {
                throw new IllegalStateException("存在同名商家冲突");
            }

            var users = db.query(
                    "SELECT id, merchant_id, role, status FROM sys_user WHERE username='demo'" + lockClause,
                    (rs, i) -> new UserRow(rs.getLong("id"), (Long) rs.getObject("merchant_id"),
                            rs.getString("role"), rs.getString("status")));
            if (users.size() != 1) {
                throw new IllegalStateException("demo 用户缺失或存在冲突");
            }
            var userRow = users.get(0);
            if (userRow.merchantId() == null || userRow.merchantId() != merchantRow.id()
                    || !"MERCHANT_ADMIN".equals(userRow.role()) || !"ACTIVE".equals(userRow.status())) {
                throw new IllegalStateException("demo 用户归属、角色或状态不符合预期");
            }
            var owner = new Owner(merchantRow.id(), userRow.id());

            Integer runningExecutions = db.queryForObject(
                    "SELECT COUNT(*) FROM agent_execution WHERE merchant_id=? AND status='RUNNING'" + lockClause,
                    Integer.class, owner.merchant());
            if (runningExecutions == null || runningExecutions > 0) {
                throw new IllegalStateException("当前存在运行中的 Demo 执行，拒绝刷新");
            }

            // 严格核验 36 件确定性商品 SKU 与归属。
            var productRows = db.query(
                    "SELECT id, sku FROM product WHERE merchant_id=?" + lockClause,
                    (rs, i) -> new ProductRow(rs.getLong("id"), rs.getString("sku")),
                    owner.merchant());
            if (productRows.size() != EXPECTED_PRODUCT_COUNT) {
                throw new IllegalStateException("Demo 商品数量不符合预期：" + productRows.size());
            }
            Map<String, Long> productIdBySku = new HashMap<>(EXPECTED_PRODUCT_COUNT * 2);
            for (var p : productRows) {
                if (productIdBySku.put(p.sku(), p.id()) != null) {
                    throw new IllegalStateException("Demo 商品 SKU 重复：" + p.sku());
                }
            }
            Set<String> expectedSkus = expectedSkus();
            if (!productIdBySku.keySet().equals(expectedSkus)) {
                throw new IllegalStateException("Demo 商品 SKU 集合不符合确定性基线");
            }

            // 严格核验 360 笔确定性订单、状态与时间顺序不变量。
            var orderRows = db.query(
                    "SELECT id, order_no, status, ordered_at, paid_at, completed_at, cancelled_at FROM orders WHERE merchant_id=?" + lockClause,
                    (rs, i) -> new OrderRow(
                            rs.getLong("id"),
                            rs.getString("order_no"),
                            rs.getString("status"),
                            readUtcInstant(rs.getObject("ordered_at", LocalDateTime.class)),
                            readUtcInstant(rs.getObject("paid_at", LocalDateTime.class)),
                            readUtcInstant(rs.getObject("completed_at", LocalDateTime.class)),
                            readUtcInstant(rs.getObject("cancelled_at", LocalDateTime.class))),
                    owner.merchant());
            if (orderRows.size() != EXPECTED_ORDER_COUNT) {
                throw new IllegalStateException("Demo 订单数量不符合预期：" + orderRows.size());
            }
            Map<String, OrderRow> orderByNo = new HashMap<>(EXPECTED_ORDER_COUNT * 2);
            Map<Long, Integer> orderIndexById = new HashMap<>(EXPECTED_ORDER_COUNT * 2);
            Instant minOrderedAt = null;
            Instant maxOrderedAt = null;
            Instant maxEventAt = null;
            for (var o : orderRows) {
                int n = parseOrderIndex(o.orderNo());
                if (orderByNo.put(o.orderNo(), o) != null) {
                    throw new IllegalStateException("Demo 订单号重复：" + o.orderNo());
                }
                orderIndexById.put(o.id(), n);
                validateOrderTimeInvariants(n, o);
                minOrderedAt = minInstant(minOrderedAt, o.orderedAt());
                maxOrderedAt = maxInstant(maxOrderedAt, o.orderedAt());
                maxEventAt = maxInstant(maxEventAt, o.orderedAt());
                maxEventAt = maxInstant(maxEventAt, o.paidAt());
                maxEventAt = maxInstant(maxEventAt, o.completedAt());
                maxEventAt = maxInstant(maxEventAt, o.cancelledAt());
            }
            if (orderByNo.size() != EXPECTED_ORDER_COUNT || !orderByNo.containsKey("DEMO-0")) {
                throw new IllegalStateException("Demo 订单编号集合不完整");
            }
            Instant currentAnchor = orderByNo.get("DEMO-0").orderedAt();
            if (!currentAnchor.equals(maxOrderedAt)) {
                throw new IllegalStateException("DEMO-0 不是最新下单记录，拒绝自动平移");
            }

            // 严格核验 360 条订单明细与商品、订单关联。
            var itemRows = db.query(
                    "SELECT order_id, line_no, product_id, quantity FROM order_item WHERE merchant_id=?" + lockClause,
                    (rs, i) -> new OrderItemRow(
                            rs.getLong("order_id"),
                            rs.getInt("line_no"),
                            rs.getLong("product_id"),
                            rs.getInt("quantity")),
                    owner.merchant());
            if (itemRows.size() != EXPECTED_ORDER_ITEM_COUNT) {
                throw new IllegalStateException("Demo 订单明细数量不符合预期：" + itemRows.size());
            }
            Set<Long> seenOrderIds = new HashSet<>(EXPECTED_ORDER_ITEM_COUNT * 2);
            for (var item : itemRows) {
                Integer orderIndex = orderIndexById.get(item.orderId());
                if (orderIndex == null || item.lineNo() != 1 || item.quantity() != 1 || !seenOrderIds.add(item.orderId())) {
                    throw new IllegalStateException("Demo 订单明细归属或结构不符合预期");
                }
                int productIndex = orderIndex / 10;
                Long expectedProductId = productIdBySku.get(skuFor(productIndex));
                if (!Objects.equals(expectedProductId, item.productId())) {
                    throw new IllegalStateException("Demo 订单明细与商品关联不一致");
                }
            }

            // 严格核验 35 笔确定性退款与对应订单关联。
            var refundRows = db.query(
                    "SELECT id, order_id, refund_no, status, requested_at, succeeded_at FROM refund WHERE merchant_id=?" + lockClause,
                    (rs, i) -> new RefundRow(
                            rs.getLong("id"),
                            rs.getLong("order_id"),
                            rs.getString("refund_no"),
                            rs.getString("status"),
                            readUtcInstant(rs.getObject("requested_at", LocalDateTime.class)),
                            readUtcInstant(rs.getObject("succeeded_at", LocalDateTime.class))),
                    owner.merchant());
            if (refundRows.size() != EXPECTED_REFUND_COUNT) {
                throw new IllegalStateException("Demo 退款数量不符合预期：" + refundRows.size());
            }
            Set<String> seenRefundNos = new HashSet<>(EXPECTED_REFUND_COUNT * 2);
            Instant minRefundAt = null;
            Instant maxRefundAt = null;
            for (var rf : refundRows) {
                int n = parseRefundIndex(rf.refundNo());
                if (!seenRefundNos.add(rf.refundNo())) {
                    throw new IllegalStateException("Demo 退款号重复：" + rf.refundNo());
                }
                OrderRow targetOrder = orderByNo.get("DEMO-" + n);
                if (targetOrder == null || targetOrder.id() != rf.orderId()
                        || !"SUCCEEDED".equals(rf.status())
                        || rf.requestedAt() == null || rf.succeededAt() == null
                        || rf.requestedAt().isBefore(targetOrder.orderedAt())
                        || rf.succeededAt().isBefore(rf.requestedAt())) {
                    throw new IllegalStateException("Demo 退款记录归属、状态或时间顺序不符合预期：" + rf.refundNo());
                }
                minRefundAt = minInstant(minRefundAt, rf.requestedAt());
                maxRefundAt = maxInstant(maxRefundAt, rf.succeededAt());
                maxEventAt = maxInstant(maxEventAt, rf.requestedAt());
                maxEventAt = maxInstant(maxEventAt, rf.succeededAt());
            }

            Instant now = clock.instant();
            // 在 NOOP_UP_TO_DATE 提前返回前校验全部现有订单与退款事件，防止异常未来时间绕过拦截。
            if (maxEventAt == null || maxEventAt.isAfter(now)) {
                throw new IllegalStateException("检测到晚于当前时间的异常未来业务事件，拒绝刷新");
            }
            LocalDate businessDate = now.atZone(BUSINESS_ZONE).toLocalDate();
            Instant businessTodayStartUtc = businessDate.atStartOfDay(BUSINESS_ZONE).toInstant();
            Instant targetAnchor = targetAnchor(now);
            long shiftMillis = Duration.between(currentAnchor, targetAnchor).toMillis();

            // 禁止自动向过去回拨日期；同周期内已达标或刚 seed 的合法新鲜数据（<= now）则幂等返回。
            if (shiftMillis <= 0) {
                return new RefreshResult(
                        database, owner, apply, false, RefreshStatus.NOOP_UP_TO_DATE,
                        businessDate, targetAnchor, 0L,
                        minOrderedAt, maxOrderedAt, minOrderedAt, maxOrderedAt,
                        minRefundAt, maxRefundAt, minRefundAt, maxRefundAt,
                        0, 0);
            }

            Instant projectedMaxEvent = maxEventAt.plusMillis(shiftMillis);
            if (projectedMaxEvent.isAfter(now) || projectedMaxEvent.isAfter(businessTodayStartUtc)) {
                throw new IllegalStateException("平移后的业务时间将超出当前上海自然日零点或落入未来，拒绝刷新");
            }

            Instant projectedMinOrdered = minOrderedAt.plusMillis(shiftMillis);
            Instant projectedMaxOrdered = maxOrderedAt.plusMillis(shiftMillis);
            Instant projectedMinRefund = minRefundAt.plusMillis(shiftMillis);
            Instant projectedMaxRefund = maxRefundAt.plusMillis(shiftMillis);

            if (!apply) {
                return new RefreshResult(
                        database, owner, false, false, RefreshStatus.WOULD_SHIFT,
                        businessDate, targetAnchor, shiftMillis,
                        minOrderedAt, maxOrderedAt, projectedMinOrdered, projectedMaxOrdered,
                        minRefundAt, maxRefundAt, projectedMinRefund, projectedMaxRefund,
                        0, 0);
            }

            long shiftMicros = Math.multiplyExact(shiftMillis, 1000L);
            int updatedOrders = db.update("""
                    UPDATE orders
                    SET ordered_at = TIMESTAMPADD(MICROSECOND, ?, ordered_at),
                        paid_at = CASE WHEN paid_at IS NULL THEN NULL ELSE TIMESTAMPADD(MICROSECOND, ?, paid_at) END,
                        completed_at = CASE WHEN completed_at IS NULL THEN NULL ELSE TIMESTAMPADD(MICROSECOND, ?, completed_at) END,
                        cancelled_at = CASE WHEN cancelled_at IS NULL THEN NULL ELSE TIMESTAMPADD(MICROSECOND, ?, cancelled_at) END
                    WHERE merchant_id = ?
                    """, shiftMicros, shiftMicros, shiftMicros, shiftMicros, owner.merchant());
            if (updatedOrders != EXPECTED_ORDER_COUNT) {
                throw new IllegalStateException("订单更新行数异常：" + updatedOrders);
            }

            int updatedRefunds = db.update("""
                    UPDATE refund
                    SET requested_at = TIMESTAMPADD(MICROSECOND, ?, requested_at),
                        succeeded_at = CASE WHEN succeeded_at IS NULL THEN NULL ELSE TIMESTAMPADD(MICROSECOND, ?, succeeded_at) END
                    WHERE merchant_id = ?
                    """, shiftMicros, shiftMicros, owner.merchant());
            if (updatedRefunds != EXPECTED_REFUND_COUNT) {
                throw new IllegalStateException("退款更新行数异常：" + updatedRefunds);
            }

            // 事务提交前复核落库后的最新时间与未来时间禁令，各列分别聚合以保持 DATETIME(3) 类型不变。
            var actualOrderMaxes = db.queryForObject("""
                    SELECT MAX(ordered_at), MAX(paid_at), MAX(completed_at), MAX(cancelled_at)
                    FROM orders WHERE merchant_id = ?
                    """, (rs, i) -> new Instant[]{
                    readUtcInstant(rs.getObject(1, LocalDateTime.class)),
                    readUtcInstant(rs.getObject(2, LocalDateTime.class)),
                    readUtcInstant(rs.getObject(3, LocalDateTime.class)),
                    readUtcInstant(rs.getObject(4, LocalDateTime.class))
            }, owner.merchant());
            var actualRefundMaxes = db.queryForObject("""
                    SELECT MAX(requested_at), MAX(succeeded_at)
                    FROM refund WHERE merchant_id = ?
                    """, (rs, i) -> new Instant[]{
                    readUtcInstant(rs.getObject(1, LocalDateTime.class)),
                    readUtcInstant(rs.getObject(2, LocalDateTime.class))
            }, owner.merchant());
            Instant actualMaxOrdered = actualOrderMaxes == null ? null : actualOrderMaxes[0];
            Instant actualMaxEvent = null;
            if (actualOrderMaxes != null) {
                for (Instant t : actualOrderMaxes) actualMaxEvent = maxInstant(actualMaxEvent, t);
            }
            if (actualRefundMaxes != null) {
                for (Instant t : actualRefundMaxes) actualMaxEvent = maxInstant(actualMaxEvent, t);
            }
            if (!targetAnchor.equals(actualMaxOrdered)
                    || actualMaxEvent == null || actualMaxEvent.isAfter(now)
                    || actualMaxEvent.isAfter(businessTodayStartUtc)) {
                throw new IllegalStateException("刷新后时间复核未通过，已回滚");
            }

            beforeRefreshCommitHook.run();

            return new RefreshResult(
                    database, owner, true, true, RefreshStatus.SHIFTED,
                    businessDate, targetAnchor, shiftMillis,
                    minOrderedAt, maxOrderedAt, projectedMinOrdered, projectedMaxOrdered,
                    minRefundAt, maxRefundAt, projectedMinRefund, projectedMaxRefund,
                    updatedOrders, updatedRefunds);
        });
    }

    private record MerchantRow(long id, String name, String status) {}
    private record UserRow(long id, Long merchantId, String role, String status) {}
    private record ProductRow(long id, String sku) {}
    private record OrderRow(long id, String orderNo, String status, Instant orderedAt, Instant paidAt,
                            Instant completedAt, Instant cancelledAt) {}
    private record OrderItemRow(long orderId, int lineNo, long productId, int quantity) {}
    private record RefundRow(long id, long orderId, String refundNo, String status, Instant requestedAt, Instant succeededAt) {}

    private static String skuFor(int productIndex) {
        return "D" + (productIndex / 6 + 1) + "-" + (productIndex + 1);
    }

    private static Set<String> expectedSkus() {
        Set<String> skus = new HashSet<>(EXPECTED_PRODUCT_COUNT * 2);
        for (int i = 0; i < EXPECTED_PRODUCT_COUNT; i++) {
            skus.add(skuFor(i));
        }
        return skus;
    }

    private static int parseOrderIndex(String orderNo) {
        if (orderNo == null || !orderNo.startsWith("DEMO-")) {
            throw new IllegalStateException("存在非预期订单号：" + orderNo);
        }
        int n;
        try {
            n = Integer.parseInt(orderNo.substring(5));
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("存在非预期订单号：" + orderNo);
        }
        if (n < 0 || n >= EXPECTED_ORDER_COUNT || !orderNo.equals("DEMO-" + n)) {
            throw new IllegalStateException("存在越界订单号：" + orderNo);
        }
        return n;
    }

    private static int parseRefundIndex(String refundNo) {
        if (refundNo == null || !refundNo.startsWith("RF-")) {
            throw new IllegalStateException("存在非预期退款号：" + refundNo);
        }
        int n;
        try {
            n = Integer.parseInt(refundNo.substring(3));
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("存在非预期退款号：" + refundNo);
        }
        if (n < 0 || n >= 350 || n % 10 != 4 || !refundNo.equals("RF-" + n)) {
            throw new IllegalStateException("存在非预期退款号：" + refundNo);
        }
        return n;
    }

    private static void validateOrderTimeInvariants(int n, OrderRow o) {
        if (o.orderedAt() == null) {
            throw new IllegalStateException("订单缺少 ordered_at：" + o.orderNo());
        }
        int k = n % 10;
        String expectedStatus = switch (k) {
            case 0 -> "CREATED";
            case 1 -> "CANCELLED";
            case 2 -> "PAID";
            default -> "COMPLETED";
        };
        if (!expectedStatus.equals(o.status())) {
            throw new IllegalStateException("订单状态不符合基线：" + o.orderNo());
        }
        switch (k) {
            case 0 -> {
                if (o.paidAt() != null || o.completedAt() != null || o.cancelledAt() != null) {
                    throw new IllegalStateException("CREATED 订单时间字段不符合基线：" + o.orderNo());
                }
            }
            case 1 -> {
                if (o.paidAt() != null || o.completedAt() != null || o.cancelledAt() == null
                        || o.cancelledAt().isBefore(o.orderedAt())) {
                    throw new IllegalStateException("CANCELLED 订单时间字段不符合基线：" + o.orderNo());
                }
            }
            case 2 -> {
                if (o.paidAt() == null || o.paidAt().isBefore(o.orderedAt())
                        || o.completedAt() != null || o.cancelledAt() != null) {
                    throw new IllegalStateException("PAID 订单时间字段不符合基线：" + o.orderNo());
                }
            }
            default -> {
                if (o.paidAt() == null || o.paidAt().isBefore(o.orderedAt())
                        || o.completedAt() == null || o.completedAt().isBefore(o.paidAt())
                        || o.cancelledAt() != null) {
                    throw new IllegalStateException("COMPLETED 订单时间字段不符合基线：" + o.orderNo());
                }
            }
        }
    }

    private static Instant readUtcInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static Instant minInstant(Instant current, Instant candidate) {
        if (candidate == null) return current;
        return current == null || candidate.isBefore(current) ? candidate : current;
    }

    private static Instant maxInstant(Instant current, Instant candidate) {
        if (candidate == null) return current;
        return current == null || candidate.isAfter(current) ? candidate : current;
    }

    private Owner owner() {
        return db.queryForObject("""
                SELECT m.id,u.id FROM merchant m JOIN sys_user u ON u.merchant_id=m.id
                WHERE m.merchant_code='SHOPPILOT_DEMO' AND m.name=? AND u.username='demo'
                AND u.role='MERCHANT_ADMIN' AND m.status='ACTIVE' AND u.status='ACTIVE'
                """, (rs,i) -> new Owner(rs.getLong(1), rs.getLong(2)), STORE);
    }

    private long lastId() { return db.queryForObject("SELECT LAST_INSERT_ID()", Long.class); }

    private void populate(Owner owner, LocalDateTime now) {
        long m = owner.merchant();
        String[][] names = {
            {"牛油果","烟熏鸡肉","藜麦","田园","大虾","紫甘蓝"}, {"照烧鸡","黑椒牛肉","菌菇","三文鱼","豆腐","玉米"},
            {"鸡蛋","芝士","金枪鱼","火腿","全麦","番茄"}, {"南瓜","蘑菇","奶油玉米","罗宋","海带","冬瓜"},
            {"柠檬","百香果","蜜桃","草莓","青提","橙子"}, {"烤薯角","毛豆","酸奶","玉米棒","鸡翅","试吃装"}};
        for (int i=0; i<36; i++) {
            String name = names[i/6][i%6] + " · " + MENUS.get(i/6);
            var price = BigDecimal.valueOf(i == 35 ? 0 : 800 + (i * 137) % 2600, 2);
            db.update("INSERT INTO product (merchant_id,sku,name,price,status) VALUES (?,?,?,?,'ON_SALE')",
                    m, "D" + (i/6+1) + "-" + (i+1), name, price);
            long product = lastId();
            for (int k=0; k<10; k++) {
                int n = i * 10 + k;
                var at = now.minusHours(n * 2L);
                String status = switch (n % 10) {
                    case 0 -> "CREATED";
                    case 1 -> "CANCELLED";
                    case 2 -> "PAID";
                    default -> "COMPLETED";
                };
                boolean paid = k >= 2;
                db.update("""
                        INSERT INTO orders (merchant_id,order_no,status,order_amount,paid_amount,ordered_at,paid_at,completed_at,cancelled_at)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """, m, "DEMO-" + n, status, price, paid ? price : BigDecimal.ZERO, at,
                        paid ? at.plusMinutes(1) : null, k >= 3 ? at.plusMinutes(20) : null, k == 1 ? at.plusMinutes(2) : null);
                long order = lastId();
                db.update("INSERT INTO order_item (merchant_id,order_id,line_no,product_id,product_name,unit_price,quantity,line_amount) VALUES (?,?,1,?,?,?,1,?)",
                        m, order, product, name, price, price);
                if (k == 4 && price.signum() > 0)
                    db.update("INSERT INTO refund (merchant_id,order_id,refund_no,status,amount,reason,requested_at,succeeded_at) VALUES (?,?,?,'SUCCEEDED',?,'演示退款',?,?)",
                            m, order, "RF-" + n, price, at.plusMinutes(25), at.plusMinutes(30));
            }
        }
        history(owner, now, "有哪些商品分类？", String.join("、", MENUS));
        history(owner, now, "有多少种商品？", "演示店共 36 种商品。");
        history(owner, now, "有哪些订单状态？", "待付款、已付款、已完成、已取消。");
    }

    private void history(Owner owner, LocalDateTime now, String question, String answer) {
        long m = owner.merchant();
        db.update("INSERT INTO conversation (merchant_id,user_id,title,next_message_seq) VALUES (?,?,?,3)",
                m, owner.user(), "【预置示例】" + question);
        long conversation = lastId();
        db.update("""
                INSERT INTO agent_execution (merchant_id,user_id,conversation_id,client_request_id,request_id,status,
                    started_at,deadline_at,finished_at,duration_ms,execution_source)
                VALUES (?,?,?,?,?,'SUCCEEDED',?,?,?,0,'CHAT_API')
                """, m, owner.user(), conversation, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                now, now.plusSeconds(45), now);
        long execution = lastId();
        db.update("""
                INSERT INTO chat_message (merchant_id,conversation_id,execution_id,seq_no,role,content,status)
                VALUES (?,?,?,1,'USER',?,'COMPLETE'), (?,?,?,2,'ASSISTANT',?,'COMPLETE')
                """, m, conversation, execution, question, m, conversation, execution, "【合成示例，未调用模型】" + answer);
    }

    // 仅在独立授权后，通过现有文档服务和索引授权链执行。禁止直接伪造 READY 状态。
    private static void index(String password) {
        try (var app = new SpringApplicationBuilder(BackendJavaApplication.class).web(WebApplicationType.NONE)
                .run("--execution.recovery.enabled=false", "--execution.agent.runtime.enabled=false")) {
            var db = app.getBean(JdbcTemplate.class);
            var owner = new DemoSeed(db).owner();
            var docs = app.getBean(KnowledgeDocuments.class);
            var sessions = app.getBean(LoginSessionService.class);
            var login = app.getBean(AuthService.class).login(new LoginRequest("demo", password));
            try {
                var identity = new ExecutionIdentity(owner.merchant(), owner.user(), sessions.readIdentity(login.accessToken()));
                for (var text : DOCS) {
                    var file = new Article(text);
                    var states = db.queryForList("SELECT index_status FROM knowledge_document WHERE merchant_id=? AND original_filename=?",
                            String.class, owner.merchant(), file.getOriginalFilename());
                    if (states.equals(List.of("READY"))) continue;
                    if (!states.isEmpty() || !"READY".equals(docs.upload(identity, file, UUID.randomUUID().toString()).get("index_status")))
                        throw new IllegalStateException();
                }
            } finally { sessions.logout(login.accessToken()); }
        }
    }

    private record Article(String text) implements MultipartFile {
        public String getName() { return "file"; }
        public String getOriginalFilename() { return text.split("：")[0] + ".md"; }
        public String getContentType() { return "text/markdown"; }
        public boolean isEmpty() { return false; }
        public long getSize() { return getBytes().length; }
        public byte[] getBytes() { return text.getBytes(StandardCharsets.UTF_8); }
        public InputStream getInputStream() { return new ByteArrayInputStream(getBytes()); }
        public void transferTo(File dest) { throw new UnsupportedOperationException(); }
    }
}
