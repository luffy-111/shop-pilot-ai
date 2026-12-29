package com.shoppilot.backend.persistence;

import org.springframework.data.redis.connection.*;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import java.lang.reflect.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.shoppilot.backend.persistence.IntegrationEndpoint.check;

/** 只开放夹具使用的同步接口。脚本的锁校验与实际写入由 Redis 原子执行。 */
final class RedisFencedConnection implements InvocationHandler {
    private final RedisConnection raw;
    private final RedisTestRun owner;

    private RedisFencedConnection(RedisConnection raw) {
        this.raw = raw;
        this.owner = RedisTestRun.activeRun();
    }

    static RedisConnection wrap(RedisConnection raw) {
        return (RedisConnection) new RedisFencedConnection(raw).view(RedisConnection.class);
    }

    private Object view(Class<?> type) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, this);
    }

    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if (name.endsWith("Commands") && method.getReturnType().isInterface()) return view(method.getReturnType());
        if (name.equals("execute")) {
            check("CLIENT".equals(args[0]) && ((byte[][])args[1]).length == 1 &&
                    "INFO".equals(new String(((byte[][])args[1])[0], UTF_8)), "仅允许 CLIENT INFO");
        }
        if (Set.of("close","isClosed","isQueueing","isPipelined","info","execute","ping",
                "dbSize","get","pTtl","ttl","exists","toString","hashCode","equals").contains(name)) {
            try { return method.invoke(raw, args); }
            catch (InvocationTargetException error) { throw error.getCause(); }
        }
        check(owner != null && owner == RedisTestRun.current(), "非本轮连接");
        synchronized (owner) {
            return switch (name) {
                case "scan" -> cursor((ScanOptions) args[0]);
                case "set" -> set(args);
                case "del" -> script("return redis.call('DEL',unpack(KEYS))", ReturnType.INTEGER,
                        ((byte[][])args[0]).length, (byte[][])args[0]);
                // 未带围栏的脚本摘要绝不下发，要求 Spring 提供脚本原文。
                case "evalSha" -> throw new InvalidDataAccessResourceUsageException("NOSCRIPT fenced session");
                case "eval" -> script(new String((byte[])args[0], UTF_8), (ReturnType)args[1],
                        (int)args[2], (byte[][])args[3]);
                default -> throw new UnsupportedOperationException("未授权 Redis 方法 " + name);
            };
        }
    }

    private Object set(Object[] args) {
        String options = "";
        var values = new ArrayList<byte[]>();
        values.add((byte[])args[0]);
        values.add((byte[])args[1]);
        if (args.length == 4) {
            var expiration = args[2] instanceof Expiration e ? e : (Expiration)args[3];
            check(!expiration.isKeepTtl() && !expiration.isUnixTimestamp(), "TTL");
            if (!expiration.isPersistent()) {
                options += ",'PX',ARGV[2]";
                values.add(Long.toString(expiration.getExpirationTimeInMilliseconds()).getBytes(UTF_8));
            }
            if (args[2] instanceof SetCondition c) check(c.getCompareCondition() == null, "SET 条件");
            String mode = args[2] instanceof SetCondition c ? c.getKeyCondition().name() : args[3].toString();
            options += switch (mode) {
                case "UPSERT" -> "";
                case "IF_ABSENT", "SET_IF_ABSENT" -> ",'NX'";
                case "IF_PRESENT", "SET_IF_PRESENT" -> ",'XX'";
                default -> throw new IllegalStateException("SET 条件不支持");
            };
        }
        return script("return redis.call('SET',KEYS[1],ARGV[1]" + options + ") and 1 or 0",
                ReturnType.BOOLEAN, 1, values.toArray(byte[][]::new));
    }

    private Object script(String source, ReturnType type, int count, byte[][] values) {
        var params = new ArrayList<>(Arrays.asList(values));
        for (int i = 0; i < count; i++) {
            String key = new String(values[i], UTF_8);
            check(key.startsWith(owner.prefix), "Redis 键越界");
            if (source.contains("redis.call('SET', KEYS[" + (i + 1) + "]") ||
                    source.contains("redis.call('SET',KEYS[" + (i + 1) + "]")) owner.register(key);
        }
        if (source.contains("redis.call('DEL'")) {
            for (int i = 0; i < count; i++) {
                String key = new String(values[i], UTF_8);
                if (Boolean.TRUE.equals(raw.keyCommands().exists(values[i]))) owner.verifyOwned(Set.of(key));
            }
        }
        params.add(count, RedisTestRun.LOCK.getBytes(UTF_8));
        params.add(owner.token.getBytes(UTF_8));
        return raw.scriptingCommands().eval((RedisTestRun.GUARD + source).getBytes(UTF_8),
                type, count + 1, params.toArray(byte[][]::new));
    }

    private Cursor<byte[]> cursor(ScanOptions options) {
        String match = options.getPattern();
        if (match == null) match = new String(options.getBytePattern(), UTF_8);
        check(match.equals(owner.prefix + "*"), "限定夹具命名空间");
        var keys = owner.scan().keySet();
        owner.verifyOwned(keys);
        var iterator = keys.stream().sorted().map(k -> k.getBytes(UTF_8)).iterator();
        return new Cursor<>() {
            private int position;
            private boolean closed;
            public boolean hasNext() { return !closed && iterator.hasNext(); }
            public byte[] next() { var bytes = iterator.next(); position++; return bytes; }
            public CursorId getId() { return CursorId.initial(); }
            public long getCursorId() { return 0; }
            public boolean isClosed() { return closed; }
            public long getPosition() { return position; }
            public void close() { closed = true; }
        };
    }
}
