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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

public final class DemoSeed {
    static final String STORE = "拾味轻食 · Demo 店";
    static final List<String> MENUS = List.of("沙拉", "轻食碗", "三明治", "汤品", "果茶", "小食");
    static final List<String> DOCS = List.of(
            "退货规则：本店未拆封的常温包装食品支持签收后七天内退货。现制餐品有质量问题请当天联系门店。",
            "营业时间：本店周一至周日每天 09:00 开始营业，晚上 20:00 停止接单。节假日以门店公告为准。",
            "配送范围：本店支持门店周边三公里配送，满三十元免配送费，未满收取五元配送费。",
            "自提规则：下单时请选择到店自提，餐品制作完成后凭取餐号在前台领取，建议三十分钟内到店。",
            "过敏原提示：部分餐品含坚果、牛奶、鸡蛋或小麦。共用操作台存在交叉接触风险，请提前咨询。",
            "发票说明：订单完成后三十天内可申请电子普通发票，请核对抬头及订单实付金额。");
    record Owner(long merchant, long user) {}
    private final JdbcTemplate db;

    DemoSeed(JdbcTemplate db) { this.db = db; }

    public static void main(String[] args) {
        try {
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
                    var source = new DriverManagerDataSource(System.getenv("DEMO_JDBC_URL"),
                            System.getenv("DEMO_DB_USER"), System.getenv("DEMO_DB_PASSWORD"));
                    var owner = new DemoSeed(new JdbcTemplate(source)).seed(password);
                    System.out.printf("Demo merchant_id=%d user_id=%d%n", owner.merchant(), owner.user());
                }
            } finally { Arrays.fill(chars, '\0'); }
        } catch (Exception failure) {
            System.err.println("演示初始化失败。请核对目标库、账号冲突、迁移和索引状态。");
            System.exit(1);
        }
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
            populate(owner, LocalDateTime.now(ZoneOffset.UTC).minusHours(1).withNano(0));
            return owner;
        });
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
