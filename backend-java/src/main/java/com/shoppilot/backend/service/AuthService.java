package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.FieldViolation;
import com.shoppilot.backend.common.response.ValidationErrorData;
import com.shoppilot.backend.common.validation.UsernameNormalizer;
import com.shoppilot.backend.dto.LoginRequest;
import com.shoppilot.backend.entity.SysUser;
import com.shoppilot.backend.mapper.SysUserMapper;
import com.shoppilot.backend.vo.LoginResponse;
import com.shoppilot.backend.vo.UserView;
import jakarta.validation.Validator;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Comparator;
import java.util.UUID;

@Service
public class AuthService {
    private final SysUserMapper users;
    private final PasswordEncoder passwords;
    private final LoginSessionService sessions;
    private final Validator validator;
    private final Clock clock;
    private final TransactionTemplate transactions;
    private final String dummyPasswordHash;

    public AuthService(SysUserMapper users, PasswordEncoder passwords, LoginSessionService sessions,
                       Validator validator, Clock clock, PlatformTransactionManager transactionManager) {
        this.users = users;
        this.passwords = passwords;
        this.sessions = sessions;
        this.validator = validator;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
        // 确保提交失败能在返回 Token 前被捕获，不加入调用方尚未提交的外层事务。
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.dummyPasswordHash = passwords.encode(UUID.randomUUID().toString());
    }

    public LoginResponse login(LoginRequest request) {
        validate(request);
        String username = UsernameNormalizer.normalize(request.username());
        SysUser user;
        try {
            user = users.findByUsername(username);
        } catch (RuntimeException exception) {
            throw translateDatabaseFailure(exception);
        }
        // 不存在的用户也执行一次匹配，凭据拒绝统一使用同一错误。
        boolean matched = passwords.matches(request.password(), user == null ? dummyPasswordHash : user.passwordHash());
        if (user == null || !matched || !isActive(user)) {
            throw new BusinessException(ErrorCode.LOGIN_FAILED);
        }

        LoginSessionService.CreatedSession session = sessions.create(user, clock.instant());
        try {
            Long expiresIn = transactions.execute(status -> {
                if (users.updateLastLoginAt(user, session.issuedAt()) != 1) {
                    throw new BusinessException(ErrorCode.LOGIN_FAILED);
                }
                // 一次有超时上限的 Redis 确认；失败则回滚本地登录时间更新。
                return sessions.remainingSeconds(session);
            });
            return new LoginResponse(session.token(), "Bearer", expiresIn, UserView.from(user));
        } catch (RuntimeException exception) {
            sessions.revokeBestEffort(session);
            throw translateDatabaseFailure(exception);
        }
    }

    private void validate(LoginRequest request) {
        if (request == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        var violations = validator.validate(request);
        if (!violations.isEmpty()) {
            var fields = violations.stream().map(v -> new FieldViolation(v.getPropertyPath().toString(), v.getMessage()))
                    .distinct().sorted(Comparator.comparing(FieldViolation::field).thenComparing(FieldViolation::reason))
                    .toList();
            throw new BusinessException(ErrorCode.PARAM_INVALID, new ValidationErrorData(fields));
        }
    }

    private boolean isActive(SysUser user) {
        if (!"ACTIVE".equals(user.status())) {
            return false;
        }
        return ("SYSTEM_ADMIN".equals(user.role()) && user.merchantId() == null)
                || ("MERCHANT_ADMIN".equals(user.role()) && user.merchantId() != null
                    && "ACTIVE".equals(user.merchantStatus()));
    }

    private RuntimeException translateDatabaseFailure(RuntimeException exception) {
        if (exception instanceof BusinessException) {
            return exception;
        }
        if (exception instanceof DataAccessResourceFailureException || exception instanceof TransientDataAccessException
                || exception instanceof CannotCreateTransactionException || exception instanceof TransactionSystemException) {
            return new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
        // SQL 实现错误等未知异常保持内部错误，不伪装成账号或密码错误。
        return exception;
    }
}
