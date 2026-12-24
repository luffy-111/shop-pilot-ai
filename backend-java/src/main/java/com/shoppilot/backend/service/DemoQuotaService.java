package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.vo.DemoQuotaView;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;

/** Demo 每日共享提问额度只读查询服务：只读事务、不加锁、不产生预留。 */
@Service
public class DemoQuotaService {
    private final DemoPolicy demo;
    private final Clock clock;
    private final TransactionTemplate reads;

    public DemoQuotaService(DemoPolicy demo, Clock clock, PlatformTransactionManager transactionManager) {
        this.demo = demo;
        this.clock = clock;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.reads.setTimeout(5);
    }

    public DemoQuotaView current(LoginPrincipal principal) {
        if (!demo.isBoundDemo(principal)) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        Instant now = clock.instant();
        try {
            var snapshot = reads.execute(status -> demo.readDailyQuestionQuota(principal, now));
            if (snapshot == null) {
                throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
            }
            return DemoQuotaView.from(snapshot, now);
        } catch (DataAccessResourceFailureException | TransientDataAccessException | TransactionException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }
}
