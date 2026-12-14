package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.SysUser;
import com.shoppilot.backend.mapper.SysUserMapper;
import com.shoppilot.backend.vo.UserView;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;

import java.util.Objects;

@Service
public class LoginAuthenticationService {
    private final LoginSessionService sessions;
    private final SysUserMapper users;

    public LoginAuthenticationService(LoginSessionService sessions, SysUserMapper users) {
        this.sessions = sessions;
        this.users = users;
    }

    public LoginPrincipal authenticate(String token) {
        return authenticateSession(sessions.readIdentity(token));
    }

    /** 复核已捕获的登录态；不需要重新持有浏览器原始 Token。 */
    public LoginPrincipal authenticateSession(LoginSessionService.SessionIdentity session) {
        SysUser user;
        try {
            user = users.findById(session.userId());
        } catch (DataAccessResourceFailureException | TransientDataAccessException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
        if (user == null) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED);
        }
        if (!"ACTIVE".equals(user.status()) || (user.merchantId() != null && !"ACTIVE".equals(user.merchantStatus()))) {
            throw new BusinessException(ErrorCode.ACCOUNT_DISABLED);
        }
        boolean validRole = ("SYSTEM_ADMIN".equals(user.role()) && user.merchantId() == null)
                || ("MERCHANT_ADMIN".equals(user.role()) && user.merchantId() != null);
        if (!validRole || !Objects.equals(session.userId(), user.id())
                || !Objects.equals(session.merchantId(), user.merchantId()) || !session.role().equals(user.role())) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED);
        }
        // 数据库查询期间退出或到期的会话不能继续使用，也不续期。
        sessions.verifyActive(session);
        boolean demo = "demo".equalsIgnoreCase(user.username()) && user.merchantId() != null
                && users.countDemoMerchant(user.merchantId()) == 1;
        return new LoginPrincipal(UserView.from(user), demo);
    }
}
