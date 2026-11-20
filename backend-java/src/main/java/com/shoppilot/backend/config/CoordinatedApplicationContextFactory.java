package com.shoppilot.backend.config;

import com.shoppilot.backend.service.ApplicationShutdownDeadline;
import org.springframework.boot.ApplicationContextFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.server.GracefulShutdownResult;
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.lang.ref.WeakReference;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 在 Spring 的关闭入口及刷新失败销毁入口之前排空，不依赖事件或 phase 超时阻止销毁。 */
public final class CoordinatedApplicationContextFactory implements ApplicationContextFactory {
    private static final Logger LOG = LoggerFactory.getLogger(CoordinatedApplicationContextFactory.class);
    @Override public ConfigurableApplicationContext create(WebApplicationType type) {
        return switch (type) {
            case NONE -> new PlainContext();
            case SERVLET -> new ServletContext();
            case REACTIVE -> throw new IllegalArgumentException("Reactive context is not supported");
        };
    }

    private interface ManagedContext { ApplicationShutdownDeadline shutdownDeadline(); }

    public static void registerShutdownCompletion(ConfigurableApplicationContext context) {
        if (context.getParent() != null || !(context instanceof ManagedContext)) return;
        var root = new WeakReference<>(context);
        // Boot 会跳过 inactive Context，但 Servlet 的最终 destroy 可能仍在执行。
        SpringApplication.getShutdownHandlers().add(() -> {
            var managed = root.get();
            if (managed != null) managed.close();
        });
    }

    public static Optional<ApplicationShutdownDeadline> managedDeadline(ApplicationContext context) {
        while (context.getParent() != null) context = context.getParent();
        return context instanceof ManagedContext managed ? Optional.of(managed.shutdownDeadline()) : Optional.empty();
    }

    private static void close(ConfigurableApplicationContext context, ApplicationShutdownDeadline shutdown, Runnable close) {
        if (context.getParent() != null) { close.run(); return; }
        if (shutdown.closingOnCurrentThread()) return;
        boolean interrupted = Thread.interrupted();
        try {
            interrupted |= shutdown.awaitDrained();
            while (!shutdown.contextCloseClaimed()) {
                try { close.run(); }
                catch (RuntimeException | Error failure) { shutdown.contextCloseFailed(failure); break; }
                // Spring 取得关闭锁前若被中断，会提前返回；没有执行者时须继续尝试。
                // 非中断的提前返回来自 Spring 自己的限时锁等待。
                interrupted |= Thread.interrupted();
            }
            interrupted |= shutdown.awaitContextClosed();
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private static void doClose(ConfigurableApplicationContext context, ApplicationShutdownDeadline shutdown, Runnable close) {
        if (context.getParent() != null) { close.run(); return; }
        if (!shutdown.claimContextClose()) return;
        boolean interrupted = Thread.interrupted();
        try {
            interrupted |= shutdown.awaitDrained();
            try {
                // Servlet 父类在 Spring 清除 active 后还要完成 WebServer.destroy()。
                close.run();
                if (!context.isActive()) shutdown.contextClosed();
                else shutdown.contextCloseFailed(new IllegalStateException("Context remained active"));
            } catch (RuntimeException | Error failure) { shutdown.contextCloseFailed(failure); }
            interrupted |= shutdown.awaitContextClosed();
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private static void destroy(ConfigurableApplicationContext context, ApplicationShutdownDeadline shutdown, Runnable destroy) {
        if (context.getParent() != null) { destroy.run(); return; }
        boolean interrupted = Thread.interrupted();
        try { interrupted |= shutdown.awaitDrained(); destroy.run(); }
        finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    public static final class PlainContext extends AnnotationConfigApplicationContext implements ManagedContext {
        private final ApplicationShutdownDeadline shutdown;
        public PlainContext() { this(new ApplicationShutdownDeadline()); }
        public PlainContext(ApplicationShutdownDeadline shutdown) { this.shutdown = shutdown; }
        @Override public ApplicationShutdownDeadline shutdownDeadline() {
            return getParent() == null ? shutdown : managedDeadline(getParent()).orElseThrow();
        }
        @Override public void close() { CoordinatedApplicationContextFactory.close(this, shutdown, super::close); }
        @Override protected void doClose() { CoordinatedApplicationContextFactory.doClose(this, shutdown, super::doClose); }
        @Override protected void destroyBeans() { destroy(this, shutdown, super::destroyBeans); }
    }

    public static final class ServletContext extends AnnotationConfigServletWebServerApplicationContext implements ManagedContext {
        private final ApplicationShutdownDeadline shutdown;
        public ServletContext() { this(new ApplicationShutdownDeadline()); }
        public ServletContext(ApplicationShutdownDeadline shutdown) { this.shutdown = shutdown; }
        @Override public ApplicationShutdownDeadline shutdownDeadline() {
            return getParent() == null ? shutdown : managedDeadline(getParent()).orElseThrow();
        }
        @Override protected void onRefresh() {
            super.onRefresh();
            if (getParent() == null) {
                var server = getWebServer();
                // 容器先拒绝新 HTTP 请求，并以自身真实的空闲通知保护其他同步请求使用的数据源。
                if (shutdown.participate(owner -> server.shutDownGracefully(result -> {
                    if (result == GracefulShutdownResult.IDLE) owner.close();
                    else LOG.error("Web server quiescence remains unconfirmed: {}", result);
                })) == null) throw new IllegalStateException("Web server started during shutdown");
            }
        }
        @Override public void close() { CoordinatedApplicationContextFactory.close(this, shutdown, super::close); }
        @Override protected void doClose() { CoordinatedApplicationContextFactory.doClose(this, shutdown, super::doClose); }
        @Override protected void destroyBeans() { destroy(this, shutdown, super::destroyBeans); }
    }
}
