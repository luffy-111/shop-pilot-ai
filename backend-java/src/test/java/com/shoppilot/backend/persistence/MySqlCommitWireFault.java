package com.shoppilot.backend.persistence;

import com.mysql.cj.MysqlConnection;
import com.mysql.cj.Query;
import com.mysql.cj.interceptors.QueryInterceptor;
import com.mysql.cj.log.Log;
import com.mysql.cj.protocol.Resultset;
import com.mysql.cj.protocol.ServerSession;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** 只转发本轮测试连接，不终结 TLS，也不记录 SQL、响应或凭据。 */
public final class MySqlCommitWireFault implements AutoCloseable {
    enum Mode { DROP_ACK, DROP_COMMAND, DROP_ACK_AND_DENY_VERIFICATION }

    private static final int TIMEOUT_MS = 6000;
    private final InetSocketAddress upstream;
    private static final ThreadLocal<MySqlCommitWireFault> CURRENT = new ThreadLocal<>();

    private final Mode mode;
    private final Runnable observeDurableState;
    private final ServerSocket listener = new ServerSocket();
    private final ExecutorService workers = Executors.newFixedThreadPool(5);
    private final ConcurrentLinkedQueue<Socket> sockets = new ConcurrentLinkedQueue<>();
    private final AtomicReference<Throwable> fault = new AtomicReference<>();
    final AtomicInteger connections = new AtomicInteger();
    final AtomicInteger armCount = new AtomicInteger();
    final AtomicInteger swallowedResponseBytes = new AtomicInteger();
    final AtomicInteger verificationLocks = new AtomicInteger();
    final AtomicInteger verificationWrites = new AtomicInteger();
    final AtomicBoolean commandForwarded = new AtomicBoolean();
    final AtomicBoolean cut = new AtomicBoolean();
    private volatile boolean armed;

    MySqlCommitWireFault(Mode mode, Runnable observeDurableState) throws IOException {
        var target = new IntegrationEndpoint(IntegrationEndpoint.Scope.RC, System.getenv());
        target.mysqlFault(Boolean.getBoolean("auth.test.mysql.fault"));
        try (var ignored = target.open()) {
            upstream = new InetSocketAddress(IntegrationEndpoint.LOOPBACK, 55823);
        } catch (java.sql.SQLException e) {
            throw new IOException("故障代理无法确认专用库身份", e);
        }
        this.mode = mode;
        this.observeDurableState = observeDurableState;
        listener.bind(new InetSocketAddress("127.0.0.1", 0));
        workers.submit(this::accept);
    }

    String jdbcUrl(String directUrl) {
        String expected = IntegrationEndpoint.url(IntegrationEndpoint.RC);
        if (!directUrl.equals(expected)) throw new IllegalArgumentException("Unexpected MySQL test target");
        String interceptor = DriverObservation.class.getName();
        return "jdbc:mysql://127.0.0.1:" + listener.getLocalPort() + "/" + IntegrationEndpoint.RC + "?"
                + directUrl.substring(directUrl.indexOf('?') + 1)
                + "&tlsVersions=TLSv1.2&socketTimeout=" + TIMEOUT_MS
                + "&queryInterceptors=" + interceptor;
    }

    <T> T duringFinish(Supplier<T> finish) {
        if (CURRENT.get() != null) throw new IllegalStateException("Overlapping wire fault");
        CURRENT.set(this);
        try {
            return finish.get();
        } finally {
            CURRENT.remove();
        }
    }

    private void accept() {
        try {
            while (!listener.isClosed()) {
                Socket client = listener.accept();
                sockets.add(client);
                int ordinal = connections.incrementAndGet();
                if (ordinal > 2 || (ordinal == 2 && mode == Mode.DROP_ACK_AND_DENY_VERIFICATION)) {
                    close(client);
                    continue;
                }
                Socket server = new Socket();
                sockets.add(server);
                server.connect(upstream, TIMEOUT_MS);
                workers.submit(() -> relay(client, server, ordinal, true));
                workers.submit(() -> relay(server, client, ordinal, false));
            }
        } catch (IOException failure) {
            if (!listener.isClosed()) fault.compareAndSet(null, failure);
        }
    }

    private void relay(Socket from, Socket to, int ordinal, boolean toServer) {
        try {
            var input = from.getInputStream();
            var output = to.getOutputStream();
            var buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                // 驱动在同步发出 COMMIT 前设闩。原连接此前响应已读完，TLS 不在此处终结。
                if (ordinal == 1 && armed) {
                    if (toServer && mode == Mode.DROP_COMMAND) {
                        cut.set(true);
                        return;
                    }
                    if (toServer) {
                        commandForwarded.set(true);
                    } else if (commandForwarded.get()) {
                        // 在独立连接确认可见之前，不把服务器返回的任何 COMMIT 字节交给驱动。
                        swallowedResponseBytes.set(count);
                        observeDurableState.run();
                        cut.set(true);
                        return;
                    }
                }
                output.write(buffer, 0, count);
                output.flush();
            }
        } catch (IOException failure) {
            if (ordinal == 1 && !cut.get() && !listener.isClosed()) fault.compareAndSet(null, failure);
        } catch (RuntimeException | AssertionError failure) {
            fault.compareAndSet(null, failure);
        } finally {
            close(from);
            close(to);
        }
    }

    void checkRelay() {
        if (fault.get() != null) throw new AssertionError("MySQL test relay failed", fault.get());
    }

    private static void close(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    @Override
    public void close() throws Exception {
        listener.close();
        sockets.forEach(MySqlCommitWireFault::close);
        workers.shutdownNow();
        if (!workers.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException("MySQL relay is still running");
    }

    public static final class DriverObservation implements QueryInterceptor {
        @Override public QueryInterceptor init(MysqlConnection connection, Properties properties, Log log) { return this; }
        @Override public boolean executeTopLevelOnly() { return true; }
        @Override public void destroy() { }

        @Override
        public <T extends Resultset> T preProcess(Supplier<String> sql, Query query) {
            var test = CURRENT.get();
            if (test == null) return null;
            String statement = sql.get();
            if (statement == null) return null;
            statement = statement.stripLeading().toUpperCase(Locale.ROOT);
            if (test.connections.get() == 1 && "COMMIT".equals(statement)) {
                test.armCount.incrementAndGet();
                test.armed = true;
            } else if (test.connections.get() == 2) {
                if (statement.startsWith("SELECT ") && statement.contains("FOR UPDATE")) {
                    test.verificationLocks.incrementAndGet();
                } else if (statement.startsWith("INSERT ") || statement.startsWith("UPDATE ")
                        || statement.startsWith("DELETE ") || statement.startsWith("REPLACE ")) {
                    test.verificationWrites.incrementAndGet();
                }
            }
            return null;
        }

        @Override
        public <T extends Resultset> T postProcess(Supplier<String> sql, Query query, T result, ServerSession session) {
            return null;
        }

    }
}
