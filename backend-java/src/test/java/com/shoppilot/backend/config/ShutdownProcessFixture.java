package com.shoppilot.backend.config;

import com.shoppilot.backend.service.ApplicationShutdownDeadline;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.Shutdown;
import org.springframework.boot.web.server.GracefulShutdownCallback;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.datasource.AbstractDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 独立 JVM 夹具：无数据库连接，不调用 System.exit；main 返回触发真实的 JVM 正常关闭。 */
public final class ShutdownProcessFixture {
    private static final AtomicLong CLOCK = new AtomicLong();
    private static final ApplicationShutdownDeadline SHUTDOWN = new ApplicationShutdownDeadline(CLOCK::get);
    private static final AtomicBoolean EXITED = new AtomicBoolean();
    private static final AtomicBoolean DESTROYED = new AtomicBoolean();
    private static final AtomicInteger CLOSES = new AtomicInteger();
    private static CountDownLatch releaseDestroy;
    private static final CountDownLatch HTTP_ENTERED = new CountDownLatch(1);
    private static final CountDownLatch RELEASE_HTTP = new CountDownLatch(1);
    private static final CountDownLatch FINAL_DESTROY = new CountDownLatch(1);
    private static ConfigurableApplicationContext root;
    private static String mode;

    public static void main(String[] args) throws Exception {
        mode = args[0];
        releaseDestroy = new CountDownLatch(mode.equals("concurrent") || finalDestroyCase() ? 1 : 0);
        var application = mode.startsWith("web") ? new SpringApplication(FixtureConfig.class, WebConfig.class)
                : new SpringApplication(FixtureConfig.class);
        application.setBannerMode(Banner.Mode.OFF); application.setLogStartupInfo(false);
        application.setWebApplicationType(mode.startsWith("web") ? WebApplicationType.SERVLET : WebApplicationType.NONE);
        application.setApplicationContextFactory(type -> type == WebApplicationType.SERVLET
                ? new CoordinatedApplicationContextFactory.ServletContext(SHUTDOWN)
                : new CoordinatedApplicationContextFactory.PlainContext(SHUTDOWN));
        if (finalDestroyCase()) SpringApplication.getShutdownHandlers().add(ShutdownProcessFixture::reportFinalHookReturn);
        application.addInitializers(CoordinatedApplicationContextFactory::registerShutdownCompletion);
        application.setDefaultProperties(Map.of("logging.level.root", "ERROR"));
        var context = application.run();
        if (finalDestroyCase()) {
            verifyFinalDestroy(context);
            return;
        }
        var operation = mode.equals("web-request") ? null : SHUTDOWN.tryEnter();
        var owner = SHUTDOWN.participate(participant -> {
            CLOCK.set(5_000_000_000L);
            marker("UNCONFIRMED:" + SHUTDOWN.state());
            if (mode.equals("web-request")) participant.close();
        });
        var worker = new Thread(() -> {
            try {
                int command;
                while ((command = System.in.read()) != -1) {
                    if (command == 'q') marker("HELD:" + (!DESTROYED.get() && context.isActive()
                            && (!mode.equals("web-request") || SHUTDOWN.inFlight() == 1)));
                    if (command == 'r' && mode.equals("web-request")) { RELEASE_HTTP.countDown(); return; }
                    if (command == 'r' && EXITED.compareAndSet(false, true)) {
                        marker("OPERATION_EXIT"); operation.close(); owner.close();
                        if (!mode.equals("concurrent")) return;
                    }
                    if (command == 'd') { releaseDestroy.countDown(); return; }
                }
            } catch (Exception failure) { throw new AssertionError(failure); }
        }, "shutdown-fixture-operation");
        worker.setDaemon(true); worker.start();
        if (mode.equals("web-request")) {
            int port = ((CoordinatedApplicationContextFactory.ServletContext) context).getWebServer().getPort();
            var request = new Thread(() -> {
                try {
                    java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + port + "/hold")).GET().build(), java.net.http.HttpResponse.BodyHandlers.discarding());
                } catch (Exception failure) { throw new AssertionError(failure); }
            }, "shutdown-fixture-http-client");
            request.setDaemon(true); request.start();
            if (!HTTP_ENTERED.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("HTTP fixture did not enter");
        }
        marker("READY");
        if (mode.equals("spring-hook")) { context.registerShutdownHook(); return; }
        if (mode.equals("jvm")) return;
        if (mode.equals("concurrent")) new Thread(context::close, "shutdown-fixture-close").start();
        runBootHook();
        if (context.isActive() || SHUTDOWN.state() != ApplicationShutdownDeadline.State.STOPPED || CLOSES.get() != 1) {
            throw new AssertionError("Context did not finish exactly once");
        }
        marker("HOOK_RETURNED");
    }

    private static void runBootHook() throws ReflectiveOperationException {
        // 在子进程调用 Boot 实际注册的 hook，不污染 Surefire JVM 的 hook 状态。
        var field = SpringApplication.class.getDeclaredField("shutdownHook"); field.setAccessible(true);
        ((Runnable) field.get(null)).run();
    }

    private static boolean finalDestroyCase() { return mode.startsWith("web-final-"); }

    private static void verifyFinalDestroy(ConfigurableApplicationContext context) throws Exception {
        root = context;
        boolean jvm = mode.equals("web-final-jvm");
        if (jvm) context.registerShutdownHook();
        var hookThread = jvm ? "SpringApplicationShutdownHook" : Thread.currentThread().getName();
        var observer = new Thread(() -> {
            try {
                int command;
                while ((command = System.in.read()) != -1) {
                    if (command == 'd') { releaseDestroy.countDown(); return; }
                    if (command == 'q') marker("HOOK_WAITING:" + awaitingFinalCompletion(hookThread));
                }
            } catch (Exception failure) { throw new AssertionError(failure); }
        }, "shutdown-fixture-observer");
        observer.setDaemon(true);
        observer.start();
        marker("READY");
        EXITED.set(true);
        var closing = new Thread(context::close, "shutdown-fixture-close");
        closing.setDaemon(true);
        closing.start();
        if (!FINAL_DESTROY.await(10, TimeUnit.SECONDS)) throw new AssertionError("Servlet destroy did not start");
        if (!jvm) {
            runBootHook();
            marker("DIRECT_HOOK_RETURNED");
        }
    }

    private static boolean awaitingFinalCompletion(String hookThread) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() - end < 0) {
            for (var entry : Thread.getAllStackTraces().entrySet()) {
                if (!entry.getKey().getName().equals(hookThread)) continue;
                for (var frame : entry.getValue()) {
                    if (frame.getClassName().equals(ApplicationShutdownDeadline.class.getName())
                            && frame.getMethodName().equals("awaitContextClosed")) return !root.isActive();
                }
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return false;
    }

    private static void reportFinalHookReturn() {
        if (SHUTDOWN.state() != ApplicationShutdownDeadline.State.STOPPED) {
            throw new AssertionError("Hook returned before Servlet destruction");
        }
        marker("HOOK_RETURNED");
    }

    private static WebServer withBlockedFinalDestroy(WebServer server) {
        return new WebServer() {
            @Override public void start() { server.start(); }
            @Override public void stop() { server.stop(); }
            @Override public int getPort() { return server.getPort(); }
            @Override public void shutDownGracefully(GracefulShutdownCallback callback) { server.shutDownGracefully(callback); }
            @Override public void destroy() {
                // JVM 用例先结束 Tomcat 自己的线程，再阻住 Servlet 最终销毁回执。
                if (mode.equals("web-final-jvm")) server.destroy();
                marker("FINAL_DESTROY_INACTIVE:" + !root.isActive());
                FINAL_DESTROY.countDown();
                try { releaseDestroy.await(); } catch (InterruptedException failure) { throw new AssertionError(failure); }
                if (mode.equals("web-final-hook")) server.destroy();
                marker("FINAL_DESTROY_FINISHED");
            }
        };
    }

    private static void marker(String text) { System.out.println("SHUTDOWN_FIXTURE:" + text); System.out.flush(); }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixtureConfig {
        @Bean(destroyMethod = "close") ProbeDataSource dataSource() { return new ProbeDataSource(); }
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class WebConfig {
        @Bean TomcatServletWebServerFactory webServerFactory() throws Exception {
            var factory = new TomcatServletWebServerFactory(0) {
                @Override public WebServer getWebServer(ServletContextInitializer... initializers) {
                    var all = new java.util.ArrayList<>(java.util.Arrays.asList(initializers));
                    all.add(servletContext -> servletContext.addServlet("hold", new HttpServlet() {
                        @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws java.io.IOException {
                            HTTP_ENTERED.countDown();
                            try { RELEASE_HTTP.await(); } catch (InterruptedException failure) { throw new AssertionError(failure); }
                            response.getWriter().write("ok"); EXITED.set(true); marker("OPERATION_EXIT");
                        }
                    }).addMapping("/hold"));
                    var server = super.getWebServer(all.toArray(ServletContextInitializer[]::new));
                    return finalDestroyCase() ? withBlockedFinalDestroy(server) : server;
                }
            };
            factory.setAddress(java.net.InetAddress.getByName("127.0.0.1"));
            factory.setShutdown(Shutdown.GRACEFUL); return factory;
        }
    }
    static final class ProbeDataSource extends AbstractDataSource implements AutoCloseable {
        @Override public Connection getConnection() throws SQLException { throw new SQLException("Isolated fixture"); }
        @Override public Connection getConnection(String user, String password) throws SQLException { return getConnection(); }
        @Override public void close() {
            if (!EXITED.get() || SHUTDOWN.inFlight() != 0) throw new AssertionError("DataSource destroyed before exit");
            marker("DESTROY_ENTERED");
            if (!finalDestroyCase()) {
                try { releaseDestroy.await(); } catch (InterruptedException failure) { throw new AssertionError(failure); }
            }
            DESTROYED.set(true); marker("DESTROYED:" + CLOSES.incrementAndGet());
        }
    }
}
