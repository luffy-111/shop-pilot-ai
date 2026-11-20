package com.shoppilot.backend.config;

import com.shoppilot.backend.service.ApplicationShutdownDeadline;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.AbstractDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CoordinatedApplicationContextTests {
    @Test void closeWaitsPastBudgetBeforeDestroyingTheRealContextAndDataSource() throws Exception {
        var clock = new AtomicLong();
        var shutdown = new ApplicationShutdownDeadline(clock::get);
        var context = new CoordinatedApplicationContextFactory.PlainContext(shutdown);
        var dataSource = new ProbeDataSource();
        context.registerBean("dataSource", ProbeDataSource.class, () -> dataSource, bean -> bean.setDestroyMethodName("close"));
        context.refresh();
        var operation = shutdown.tryEnter();
        var stopping = new CountDownLatch(1);
        var participant = shutdown.participate(() -> { clock.set(5_000_000_000L); stopping.countDown(); });
        var threads = Executors.newFixedThreadPool(2);
        try {
            var first = threads.submit(context::close);
            assertThat(stopping.await(5, TimeUnit.SECONDS)).isTrue();
            var epoch = shutdown.epoch();
            assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPING_UNCONFIRMED);
            var second = threads.submit(context::close);
            assertThat(context.isActive()).isTrue();
            assertThat(dataSource.closed).isFalse();
            assertThat(first.isDone()).isFalse();
            operation.close();
            assertThat(dataSource.closed).isFalse();
            participant.close();
            first.get(5, TimeUnit.SECONDS); second.get(5, TimeUnit.SECONDS);
            assertThat(context.isActive()).isFalse();
            assertThat(dataSource.closes).hasValue(1);
            assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPED);
            context.close(); assertThat(shutdown.epoch()).isSameAs(epoch);
        } finally { operation.close(); participant.close(); threads.shutdown(); context.close(); }
    }

    @Test void idleCloseCompletesNormallyWithoutInventingAnUnconfirmedOperation() {
        var shutdown = new ApplicationShutdownDeadline();
        var context = new CoordinatedApplicationContextFactory.PlainContext(shutdown);
        context.refresh(); context.close();
        assertThat(context.isActive()).isFalse();
        assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPED);
        assertThat(shutdown.inFlight()).isZero();
    }

    @Test void closingChildDoesNotBeginRootShutdownOrReleaseItsOperations() {
        var root = new CoordinatedApplicationContextFactory.PlainContext(); root.refresh();
        var child = new CoordinatedApplicationContextFactory.PlainContext(); child.setParent(root); child.refresh();
        var operation = root.shutdownDeadline().tryEnter();
        try {
            assertThat(child.shutdownDeadline()).isSameAs(root.shutdownDeadline());
            child.close();
            assertThat(root.isActive()).isTrue();
            assertThat(root.shutdownDeadline().epoch()).isNull();
            assertThat(root.shutdownDeadline().inFlight()).isEqualTo(1);
        } finally { operation.close(); root.close(); }
    }

    @Test void reentrantCloseDuringBeanDestructionDoesNotWaitOnItself() {
        var context = new CoordinatedApplicationContextFactory.PlainContext();
        var destroyed = new AtomicInteger();
        context.registerBean("probe", AutoCloseable.class, () -> () -> { context.close(); destroyed.incrementAndGet(); },
                bean -> bean.setDestroyMethodName("close"));
        context.refresh(); context.close();
        assertThat(destroyed).hasValue(1);
        assertThat(context.shutdownDeadline().state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPED);
    }

    @Test void interruptedCloseStillWaitsForExitAndRestoresInterruptAfterDestruction() throws Exception {
        var context = new CoordinatedApplicationContextFactory.PlainContext();
        var dataSource = new ProbeDataSource();
        context.registerBean("dataSource", ProbeDataSource.class, () -> dataSource, bean -> bean.setDestroyMethodName("close"));
        context.refresh(); var operation = context.shutdownDeadline().tryEnter();
        var entered = new CountDownLatch(1);
        var owner = context.shutdownDeadline().participate(entered::countDown);
        var threads = Executors.newSingleThreadExecutor();
        try {
            var closing = threads.submit(() -> { Thread.currentThread().interrupt(); context.close(); return Thread.currentThread().isInterrupted(); });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(dataSource.closed).isFalse(); assertThat(closing.isDone()).isFalse();
            operation.close(); owner.close();
            assertThat(closing.get(5, TimeUnit.SECONDS)).isTrue(); assertThat(dataSource.closed).isTrue();
        } finally { operation.close(); owner.close(); threads.shutdown(); context.close(); }
    }

    @Test void refreshFailureCannotBypassTheDrainBeforeDestroyingBeans() throws Exception {
        var context = new CoordinatedApplicationContextFactory.PlainContext();
        var dataSource = new ProbeDataSource();
        var entered = new CountDownLatch(1);
        var operation = context.shutdownDeadline().tryEnter();
        context.registerBean("dataSource", ProbeDataSource.class, () -> dataSource, bean -> bean.setDestroyMethodName("close"));
        context.registerBean("failure", Object.class, () -> { entered.countDown(); throw new IllegalStateException("fixture startup failure"); },
                bean -> bean.setDependsOn("dataSource"));
        var threads = Executors.newSingleThreadExecutor();
        try {
            var refresh = threads.submit(context::refresh);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(dataSource.closed).isFalse(); assertThat(refresh.isDone()).isFalse();
            operation.close();
            assertThatThrownBy(() -> refresh.get(5, TimeUnit.SECONDS)).hasRootCauseMessage("fixture startup failure");
            assertThat(dataSource.closed).isTrue();
        } finally { operation.close(); threads.shutdown(); context.close(); }
    }

    @Test void interruptAfterDrainCannotStrandTheOnlyClosingThread() throws Exception {
        var shutdown = spy(new ApplicationShutdownDeadline());
        var injectInterrupt = new AtomicBoolean(true);
        doAnswer(call -> {
            var interrupted = (boolean) call.callRealMethod();
            if (injectInterrupt.getAndSet(false)) Thread.currentThread().interrupt();
            return interrupted;
        }).when(shutdown).awaitDrained();
        var context = new CoordinatedApplicationContextFactory.PlainContext(shutdown);
        var dataSource = new ProbeDataSource();
        context.registerBean("dataSource", ProbeDataSource.class, () -> dataSource,
                bean -> bean.setDestroyMethodName("close"));
        context.refresh();
        var threads = Executors.newSingleThreadExecutor();
        try {
            var close = threads.submit(() -> {
                context.close();
                return Thread.interrupted();
            });
            assertThat(close.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(context.isActive()).isFalse();
            assertThat(dataSource.closes).hasValue(1);
            assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPED);
        } finally {
            threads.shutdown();
            context.close();
        }
    }

    static final class ProbeDataSource extends AbstractDataSource implements AutoCloseable {
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger closes = new AtomicInteger();
        @Override public Connection getConnection() throws SQLException { throw new SQLException("Isolated fixture"); }
        @Override public Connection getConnection(String user, String password) throws SQLException { return getConnection(); }
        @Override public void close() { closes.incrementAndGet(); closed.set(true); }
    }
}
