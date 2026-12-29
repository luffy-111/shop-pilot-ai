package com.shoppilot.backend.persistence;

import com.shoppilot.backend.service.ExecutionGrantService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FixtureCleanupTests {
    ExecutionFixture fixture() {
        var f=new ExecutionFixture(){};
        f.dataSource=mock(HikariDataSource.class);f.jdbc=mock(JdbcTemplate.class);
        f.redis=mock(StringRedisTemplate.class);f.grants=mock(ExecutionGrantService.class);
        when(f.dataSource.getJdbcUrl()).thenReturn(IntegrationEndpoint.url(IntegrationEndpoint.RC));
        when(f.dataSource.getUsername()).thenReturn(IntegrationEndpoint.RC_USER);
        when(f.jdbc.queryForObject("SELECT DATABASE()",String.class)).thenReturn(IntegrationEndpoint.RC);
        when(f.jdbc.queryForObject("SELECT @@session.time_zone",String.class)).thenReturn("+00:00");
        var factory=mock(LettuceConnectionFactory.class);when(f.redis.getConnectionFactory()).thenReturn(factory);
        when(factory.getHostName()).thenReturn(IntegrationEndpoint.LOOPBACK);when(factory.getPort()).thenReturn(IntegrationEndpoint.REDIS_PORT);when(factory.getDatabase()).thenReturn(15);
        @SuppressWarnings("unchecked") Cursor<String> cursor=mock(Cursor.class);
        when(f.redis.scan(any(ScanOptions.class))).thenReturn(cursor);
        f.merchant=1;f.user=2;f.name="本轮标识";f.ownedConversations.add(3L);f.ownedExecutions.put(4L,3L);
        return f;
    }

    @Test void successfulRevokeAndDatabaseCleanupPass() {
        var f=fixture();f.cleanup();f.resources.afterEach(null);
        verify(f.grants).revoke(1L,2L,3L,4L);
        verify(f.jdbc).update("DELETE FROM agent_execution WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?",4L,1L,2L,3L);
    }
    @Test void revokeFailureStillAttemptsAllDatabaseDeletesAndFailsTest() {
        var f=fixture();var failure=new IllegalStateException("Redis 故障");doThrow(failure).when(f.grants).revoke(1L,2L,3L,4L);
        f.cleanup();
        verify(f.jdbc).update("DELETE FROM merchant WHERE id=? AND merchant_code=?",1L,"本轮标识");
        assertThatThrownBy(()->f.resources.afterEach(null)).isInstanceOf(AssertionError.class)
                .satisfies(t->assertThat(t.getSuppressed()[0]).hasCause(failure));
    }
    @Test void databaseDeleteFailureDoesNotBlockOtherDeletes() {
        var f=fixture();doThrow(new IllegalStateException("删除失败")).when(f.jdbc).update("DELETE FROM chat_message WHERE merchant_id=? AND conversation_id=? AND execution_id=?",1L,3L,4L);
        f.cleanup();verify(f.jdbc).update("DELETE FROM sys_user WHERE id=? AND merchant_id=? AND username=?",2L,1L,"本轮标识");
        verify(f.jdbc).update("DELETE FROM merchant WHERE id=? AND merchant_code=?",1L,"本轮标识");
        assertThatThrownBy(()->f.resources.afterEach(null)).isInstanceOf(AssertionError.class);
    }
    @Test void databaseUnavailableStillRevokesKnownExactGrant() {
        var f=fixture();when(f.jdbc.queryForObject("SELECT DATABASE()",String.class)).thenThrow(new IllegalStateException("数据库离线"));
        f.cleanup();verify(f.grants).revoke(1L,2L,3L,4L);
        verify(f.jdbc,never()).update(anyString(),any(Object[].class));
        assertThatThrownBy(()->f.resources.afterEach(null)).isInstanceOf(AssertionError.class);
    }
    @ParameterizedTest @ValueSource(strings={"Redis","MySQL"})
    void originalTestFailureRemainsPrimaryWithCleanupFailureSuppressed(String resource) {
        var cleanup=new FixtureCleanup();var original=new AssertionError("原始断言");var failure=new IllegalStateException(resource);
        assertThatThrownBy(()->cleanup.handleTestExecutionException(null,original)).isSameAs(original);
        cleanup.attempt("清理 "+resource,()->{throw failure;});cleanup.afterEach(null);
        assertThat(original.getSuppressed()).hasSize(1);
        assertThat(original.getSuppressed()[0].getSuppressed()[0]).hasCause(failure);
    }
    @Test void multipleCleanupFailuresAreAllReportedAndSuccessCannotHideThem() {
        var cleanup=new FixtureCleanup();var a=new IllegalStateException("a");var b=new AssertionError("b");
        cleanup.attempt("a",()->{throw a;});cleanup.attempt("b",()->{throw b;});
        assertThatThrownBy(()->cleanup.afterEach(null)).satisfies(t->{
            assertThat(t.getSuppressed()).hasSize(2);assertThat(t.getSuppressed()[0]).hasCause(a);assertThat(t.getSuppressed()[1]).hasCause(b);
        });
    }
    @Test void partialInitializationCleansOnlyKnownMerchant() {
        var f=fixture();f.user=0;f.ownedConversations.clear();f.ownedExecutions.clear();
        f.cleanup();f.resources.afterEach(null);verifyNoInteractions(f.grants);
        verify(f.jdbc).update("DELETE FROM merchant WHERE id=? AND merchant_code=?",1L,"本轮标识");
        verify(f.jdbc,never()).update(eq("DELETE FROM sys_user WHERE id=? AND merchant_id=? AND username=?"),any(),any(),any());
    }
    @Test void normalThreadTerminationPrecedesCleanup() throws Exception {
        var cleanup=new FixtureCleanup();var pool=cleanup.pool(1);var task=pool.submit(()->42);
        assertThat(task.get(2,TimeUnit.SECONDS)).isEqualTo(42);
        assertThat(cleanup.canClean("merchant=1")).isTrue();assertThat(pool.isTerminated()).isTrue();cleanup.afterEach(null);
    }
    @Test void unterminatedWorkerCancelsFutureAndPreventsFixtureAccess() throws Exception {
        var f=fixture();var executor=mock(ExecutorService.class);var pool=f.resources.manage(executor);var task=pool.submit(()->42);
        when(executor.awaitTermination(anyLong(),any())).thenReturn(false);when(executor.isTerminated()).thenReturn(false);
        f.cleanup();verify(executor).shutdownNow();verify(executor).awaitTermination(anyLong(),any());assertThat(task.isCancelled()).isTrue();
        verifyNoInteractions(f.jdbc,f.grants,f.redis);
        assertThatThrownBy(()->f.resources.afterEach(null)).hasMessageContaining("清理失败").satisfies(t->
                assertThat(t.getSuppressed()).anySatisfy(e->assertThat(e).hasMessageContaining("merchant=1")));
    }
    @Test void exceptionalFutureStillHasBoundedTerminationAndNoLiveWorker() {
        var cleanup=new FixtureCleanup();var pool=cleanup.pool(1);
        try {
            var task=pool.submit(()->{throw new IllegalStateException("任务失败");});
            assertThatThrownBy(()->task.get(2,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(IllegalStateException.class);
        } finally {cleanup.stopWorkers();}
        assertThat(pool.isTerminated()).isTrue();assertThat(cleanup.canClean("merchant=1")).isTrue();
        assertThatThrownBy(()->cleanup.afterEach(null)).satisfies(t->assertThat(t.getSuppressed()[0]).hasCauseInstanceOf(IllegalStateException.class));
    }
    @Test void interruptionIsRestoredAndUnsafeCleanupRemainsForbidden() throws Exception {
        var cleanup=new FixtureCleanup();var executor=mock(ExecutorService.class);cleanup.manage(executor);
        when(executor.awaitTermination(anyLong(),any())).thenThrow(new InterruptedException("等待被中断"));
        try {
            assertThat(cleanup.canClean("merchant=1")).isFalse();assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThatThrownBy(()->cleanup.afterEach(null)).isInstanceOf(AssertionError.class);
        } finally {Thread.interrupted();}
    }
    @Test void initializationFailureAlsoKeepsCleanupErrorsSuppressed() {
        var cleanup=new FixtureCleanup();var original=new IllegalStateException("初始化失败");
        assertThatThrownBy(()->cleanup.handleBeforeEachMethodExecutionException(null,original)).isSameAs(original);
        cleanup.attempt("清理半初始化夹具",()->{throw new AssertionError("清理失败");});cleanup.afterEach(null);
        assertThat(original.getSuppressed()).hasSize(1);
    }
    @Test void timedOutFutureIsInterruptedAndAwaitedBeforeCleanup() throws Exception {
        var cleanup=new FixtureCleanup();var pool=cleanup.pool(1);var entered=new CountDownLatch(1);var exited=new CountDownLatch(1);
        try {
            var task=pool.submit(()->{entered.countDown();try {new CountDownLatch(1).await();} catch(InterruptedException e){Thread.currentThread().interrupt();}finally{exited.countDown();}});
            assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(()->task.get(10,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        } finally {cleanup.stopWorkers();}
        assertThat(pool.isTerminated()).isTrue();assertThat(exited.getCount()).isZero();assertThat(cleanup.canClean("merchant=1")).isTrue();cleanup.afterEach(null);
    }
    @Test void unobservedTaskFailureCannotBeReportedAsSuccess() throws Exception {
        var cleanup=new FixtureCleanup();var pool=cleanup.pool(1);var finished=new CountDownLatch(1);
        pool.submit(()->{try{throw new AssertionError("后台断言失败");}finally{finished.countDown();}});
        assertThat(finished.await(2,TimeUnit.SECONDS)).isTrue();
        // 确认任务结束，但故意不读取 Future，清理机制仍须暴露后台异常。
        pool.shutdown();assertThat(pool.awaitTermination(2,TimeUnit.SECONDS)).isTrue();
        cleanup.stopWorkers();
        assertThatThrownBy(()->cleanup.afterEach(null)).satisfies(t->assertThat(t.getSuppressed()[0]).hasCauseInstanceOf(AssertionError.class));
    }
}
