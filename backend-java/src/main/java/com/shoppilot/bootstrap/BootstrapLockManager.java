package com.shoppilot.bootstrap;

/**
 * 初始化互斥锁抽象；锁必须覆盖整个数据库事务提交或回滚周期。
 */
public interface BootstrapLockManager {
    /**
     * 获取独占初始化锁。
     *
     * @param timeoutSeconds 等待锁的超时秒数（0 表示不等待，并发时立即拒绝）
     * @return 锁句柄；调用 close() 时在同一专用连接上释放锁并关闭连接
     */
    LockHandle acquire(int timeoutSeconds);

    interface LockHandle extends AutoCloseable {
        @Override
        void close();
    }
}
