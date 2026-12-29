package com.shoppilot.backend.persistence;

import java.io.*;
import java.net.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.shoppilot.backend.persistence.IntegrationEndpoint.check;

// 审计账号只有 AUTH 后的只读命令，不要求 HELLO 或 PING。断开即失败。
final class RedisAuditChannel implements AutoCloseable {
    private final Socket socket = new Socket();
    private final DataInputStream input;
    private final OutputStream output;

    RedisAuditChannel(boolean audit) throws IOException {
        String user = audit ? "shop_pilot_rc_audit" : IntegrationEndpoint.RC_REDIS_USER;
        String prefix = audit ? "AUTH_TEST_REDIS_AUDIT_" : "AUTH_TEST_REDIS_";
        var env = System.getenv();
        new IntegrationEndpoint(IntegrationEndpoint.Scope.RC, env);
        check(user.equals(env.get(prefix + "USERNAME")), "Redis 独立身份");
        var password = env.get(prefix + "PASSWORD");
        check(password != null && !password.isBlank() && (!audit ||
                !password.equals(env.get("AUTH_TEST_REDIS_PASSWORD"))), "Redis 独立凭据");
        try {
            socket.connect(new InetSocketAddress(IntegrationEndpoint.LOOPBACK, IntegrationEndpoint.REDIS_PORT), 5000);
            socket.setSoTimeout(5000);
            input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            output = new BufferedOutputStream(socket.getOutputStream());
            check("OK".equals(call("AUTH", user, password)), "Redis AUTH");
            String info = (String) call("INFO", "server");
            check(info.lines().anyMatch(("run_id:" + env.get("AUTH_TEST_REDIS_RUN_ID"))::equals)
                    && info.lines().anyMatch("tcp_port:32184"::equals)
                    && info.lines().anyMatch("redis_version:7.0.15"::equals), "Redis 实例");
            check("OK".equals(call("SELECT", "15")), "Redis SELECT");
            var fields = Arrays.asList(call("CLIENT", "INFO").toString().trim().split(" +"));
            check(fields.contains("db=15") && fields.contains("user=" + user), "Redis CLIENT");
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    synchronized Object call(String... args) {
        try {
            output.write(("*" + args.length + "\r\n").getBytes(UTF_8));
            for (String value : args) {
                byte[] bytes = value.getBytes(UTF_8);
                output.write(("$" + bytes.length + "\r\n").getBytes(UTF_8));
                output.write(bytes);
                output.write('\r');
                output.write('\n');
            }
            output.flush();
            return read();
        } catch (IOException e) {
            try { close(); } catch (IOException suppressed) { e.addSuppressed(suppressed); }
            throw new UncheckedIOException(e);
        }
    }

    private Object read() throws IOException {
        int type = input.readUnsignedByte();
        var line = new StringBuilder();
        for (int b; (b = input.readUnsignedByte()) != '\r'; ) {
            if (line.length() > 4096) throw new IOException("RESP header");
            line.append((char)b);
        }
        if (input.readUnsignedByte() != '\n') throw new IOException("RESP LF");
        if (type == '+') return line.toString();
        if (type == '-') throw new IOException("Redis command denied or failed");
        long length = Long.parseLong(line.toString());
        if (type == ':') return length;
        if (type == '$' && length == -1) return null;
        if (length < 0 || length > 4194304) throw new IOException("RESP size");
        if (type == '*') {
            var values = new ArrayList<>();
            for (int i = 0; i < length; i++) values.add(read());
            return values;
        }
        if (type != '$') throw new IOException("RESP type");
        byte[] bytes = new byte[(int)length];
        input.readFully(bytes);
        if (input.readUnsignedShort() != 3338) throw new IOException("RESP bulk");
        var result = new String(bytes, UTF_8);
        check(Arrays.equals(bytes, result.getBytes(UTF_8)), "非 UTF-8 测试数据");
        return result;
    }

    public void close() throws IOException { socket.close(); }
}
