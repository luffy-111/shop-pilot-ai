package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.extension.*;
import java.util.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.shoppilot.backend.persistence.IntegrationEndpoint.check;

/** 一个测试类一个独占期。锁过期后旧令牌即使经 Lettuce 重发也不能写入。 */
final class RedisTestRun implements BeforeAllCallback, AfterAllCallback {
    static final String LOCK = "sp:rc:p1-02:exclusive";
    static final String GUARD = """
            if redis.call('GET',KEYS[#KEYS]) ~= ARGV[#ARGV] then return redis.error_reply('RC lease lost') end
            table.remove(KEYS)
            table.remove(ARGV)
            """;
    interface Commands { Object call(String... args); }
    record State(String type, long pttl, String digest) {}
    private static volatile RedisTestRun active;
    final String prefix;
    final String token = UUID.randomUUID().toString();
    private RedisAuditChannel audit, business;
    private final Set<String> attempted = new HashSet<>();
    private boolean closing;

    RedisTestRun(String prefix) {
        check(prefix.matches("shop-pilot:test:[a-z-]+:(?:redis:)?[0-9a-f-]{36}:"), "独立测试前缀");
        this.prefix = prefix;
    }

    static RedisTestRun activeRun() { return active; }

    static final class Suite implements BeforeAllCallback, AfterAllCallback {
        private final String prefix;
        Suite(String prefix) { this.prefix = prefix; }
        private final ExtensionContext.Namespace space = ExtensionContext.Namespace.create(Suite.class);
        public void beforeAll(ExtensionContext ctx) throws Exception {
            var run = new RedisTestRun(prefix);
            run.beforeAll(ctx);
            ctx.getStore(space).put(ctx.getUniqueId(), run);
        }
        public void afterAll(ExtensionContext ctx) throws Exception {
            var run = ctx.getStore(space).remove(ctx.getUniqueId(), RedisTestRun.class);
            if (run != null) run.afterAll(ctx);
        }
    }

    void verifyOwned(Set<String> keys) {
        check(attempted.containsAll(keys), "审计发现未知键");
    }

    static RedisTestRun current() {
        return Objects.requireNonNull(active, "缺少 Redis 测试独占期");
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static Map<String, State> snapshot(Commands source, Runnable checkLease) {
        checkLease.run();
        var keys = new TreeSet<String>();
        var cursors = new HashSet<String>();
        String cursor = "0";
        do {
            check(cursors.add(cursor), "SCAN 游标未前进");
            var page = (List<?>) source.call("SCAN", cursor, "COUNT", "128");
            cursor = (String) page.get(0);
            for (Object key : (List<?>) page.get(1)) keys.add((String)key);
        } while (!cursor.equals("0"));
        keys.remove(LOCK);
        var result = new TreeMap<String,State>();
        for (String key : keys) {
            String type = (String) source.call("TYPE", key);
            if ("none".equals(type)) continue;
            check("string".equals(type), "未知 Redis 类型，保留现场");
            String value = (String) source.call("GET", key);
            long ttl = (long) source.call("PTTL", key);
            if (ttl == -2) continue;
            check(value != null && ttl >= -1, "快照期间键改变");
            result.put(key, new State(type, ttl, digest(value)));
        }
        checkLease.run();
        return Map.copyOf(result);
    }

    void acquire(Commands writer) {
        check("OK".equals(writer.call("SET", LOCK, token, "NX", "PX", "900000")), "Redis 已被占用");
    }

    void verify(Commands writer) {
        check(token.equals(writer.call("GET", LOCK)), "Redis 独占已丢失");
    }

    void release(Commands writer) {
        check(Long.valueOf(1).equals(writer.call("EVAL",
                "if redis.call('GET',KEYS[1]) == ARGV[1] then return redis.call('DEL',KEYS[1]) end return 0",
                "1", LOCK, token)), "Redis 解锁失败");
    }

    public void beforeAll(ExtensionContext context) throws Exception {
        audit = new RedisAuditChannel(true);
        boolean acquired = false;
        try {
            business = new RedisAuditChannel(false);
            acquire(business::call);
            acquired = true;
            check(scan().isEmpty(), "DB15 有既存键，拒绝写入");
            active = this;
            System.out.println("RC Redis baseline=empty run=" + digest(token).substring(0,12));
        } catch (Throwable failure) {
            try (var reader = audit; var writer = business) {
                if (acquired) release(writer::call);
            } catch (Exception e) { failure.addSuppressed(e); }
            throw failure;
        }
    }

    synchronized Map<String, State> scan() {
        return snapshot(audit::call, () -> verify(business::call));
    }

    synchronized void register(String key) {
        check(!closing && key.startsWith(prefix) && key.length() > prefix.length(), "拒绝越界或迟到写入");
        attempted.add(key);
    }

    void reconcile(Commands reader, Commands writer) {
        var found = snapshot(reader, () -> verify(writer));
        check(attempted.containsAll(found.keySet()), "发现未登记键，保留现场");
        for (var entry : found.entrySet()) {
            String key = entry.getKey();
            String value = (String) reader.call("GET", key);
            if (value == null) continue;
            check(entry.getValue().digest().equals(digest(value)), "残留内容变化");
            var result = writer.call("EVAL", GUARD +
                    "if redis.call('GET',KEYS[1]) == ARGV[1] then return redis.call('DEL',KEYS[1]) end return 0",
                    "2", key, LOCK, value, token);
            check(Long.valueOf(1).equals(result), "定向清理失败");
        }
        check(snapshot(reader, () -> verify(writer)).isEmpty(), "清理复核失败");
        System.out.printf("RC Redis observed=%d remaining=0%n", found.size());
    }

    public synchronized void afterAll(ExtensionContext context) throws Exception {
        if (active != this) return;
        closing = true;
        active = null;
        try (var reader = audit; var writer = business) {
            try { reconcile(reader::call, writer::call); }
            finally { release(writer::call); }
        }
    }
}
