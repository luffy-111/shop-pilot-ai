package com.shoppilot.bootstrap;

import com.shoppilot.backend.mapper.MerchantMapper;
import com.shoppilot.backend.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Locale;

/**
 * 生产环境一次性初始商家与管理员账号初始化服务。
 * <p>
 * 强制顺序：输入参数校验 → 获取连接级 MySQL 命名锁 → 开启独立事务 →
 * 检查 merchant 与 sys_user 均为空 → 创建 ACTIVE 商家 → 创建 ACTIVE MERCHANT_ADMIN →
 * 事务提交 → 释放命名锁 → 仅在提交成功后返回结果。
 */
public class MerchantBootstrapService {
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String ROLE_MERCHANT_ADMIN = "MERCHANT_ADMIN";
    public static final int DEFAULT_LOCK_TIMEOUT_SECONDS = 0;

    private static final Logger log = LoggerFactory.getLogger(MerchantBootstrapService.class);

    private final MerchantMapper merchantMapper;
    private final SysUserMapper sysUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final TransactionTemplate transactions;
    private final BootstrapLockManager lockManager;
    private final int lockTimeoutSeconds;

    public MerchantBootstrapService(MerchantMapper merchantMapper,
                                    SysUserMapper sysUserMapper,
                                    PasswordEncoder passwordEncoder,
                                    PlatformTransactionManager transactionManager,
                                    BootstrapLockManager lockManager) {
        this(merchantMapper, sysUserMapper, passwordEncoder, transactionManager, lockManager,
                DEFAULT_LOCK_TIMEOUT_SECONDS);
    }

    MerchantBootstrapService(MerchantMapper merchantMapper,
                             SysUserMapper sysUserMapper,
                             PasswordEncoder passwordEncoder,
                             PlatformTransactionManager transactionManager,
                             BootstrapLockManager lockManager,
                             int lockTimeoutSeconds) {
        this.merchantMapper = merchantMapper;
        this.sysUserMapper = sysUserMapper;
        this.passwordEncoder = passwordEncoder;
        this.lockManager = lockManager;
        this.lockTimeoutSeconds = lockTimeoutSeconds;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.transactions.setTimeout(15);
    }

    /**
     * 执行生产一次性初始化；仅在 merchant 与 sys_user 均为空时允许原子创建。
     */
    public BootstrapResult bootstrap(BootstrapRequest request) {
        if (request == null) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, "初始化请求不能为空");
        }
        String normalizedUsername = request.validateAndNormalizeUsername();

        // 命名锁必须在外层包裹整个 TransactionTemplate，确保锁覆盖完整 COMMIT / ROLLBACK。
        try (BootstrapLockManager.LockHandle ignored = lockManager.acquire(lockTimeoutSeconds)) {
            BootstrapResult result = executeBootstrapTransaction(request, normalizedUsername, true);
            log.info("生产初始商家与管理员初始化提交成功: merchantId={}, merchantCode={}, userId={}, username={}, role={}, status={}",
                    result.merchantId(), result.merchantCode(), result.userId(),
                    result.username(), result.role(), result.userStatus());
            return result;
        }
    }

    /**
     * 仅供同包受控测试验证数据库唯一约束（uk_merchant_code / uk_user_username）与事务回滚，不对外暴露。
     */
    BootstrapResult createWithoutEmptyTableGuardForTest(BootstrapRequest request) {
        if (request == null) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, "初始化请求不能为空");
        }
        String normalizedUsername = request.validateAndNormalizeUsername();
        return executeBootstrapTransaction(request, normalizedUsername, false);
    }

    private BootstrapResult executeBootstrapTransaction(BootstrapRequest request,
                                                        String normalizedUsername,
                                                        boolean requireEmptyTables) {
        try {
            BootstrapResult result = transactions.execute(status -> {
                if (requireEmptyTables) {
                    assertTablesEmpty();
                }
                return insertMerchantAndAdmin(request, normalizedUsername);
            });
            if (result == null) {
                throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED, "初始化事务未返回结果，已中止");
            }
            return result;
        } catch (BootstrapException ex) {
            throw ex;
        } catch (DuplicateKeyException ex) {
            throw translateDuplicateKey(ex);
        } catch (DataIntegrityViolationException ex) {
            throw translateIntegrityViolation(ex);
        } catch (RuntimeException ex) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "初始化事务执行或提交失败，已回滚且未留下半初始化状态", ex);
        }
    }

    private void assertTablesEmpty() {
        long merchantCount = merchantMapper.countAll();
        if (merchantCount > 0) {
            throw new BootstrapException(BootstrapErrorCode.MERCHANT_ALREADY_EXISTS,
                    "检测到 merchant 表非空（现有记录数=" + merchantCount + "），拒绝执行一次性初始化");
        }
        long userCount = sysUserMapper.countAll();
        if (userCount > 0) {
            throw new BootstrapException(BootstrapErrorCode.USER_ALREADY_EXISTS,
                    "检测到 sys_user 表非空（现有记录数=" + userCount + "），拒绝执行一次性初始化");
        }
    }

    private BootstrapResult insertMerchantAndAdmin(BootstrapRequest request, String normalizedUsername) {
        var newMerchant = new MerchantMapper.NewMerchant(
                request.merchantCode(),
                request.merchantName(),
                STATUS_ACTIVE
        );
        int merchantRows = merchantMapper.insert(newMerchant);
        if (merchantRows != 1 || newMerchant.getId() == null || newMerchant.getId() <= 0) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "创建初始商家失败，事务已回滚");
        }

        // 严格复用项目冻结的 BCryptPasswordEncoder(12)，不在日志中输出明文或哈希。
        String passwordHash = passwordEncoder.encode(request.rawPassword());
        if (passwordHash == null || passwordHash.isBlank()) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "生成密码哈希失败，事务已回滚");
        }

        var newUser = new SysUserMapper.NewUser(
                newMerchant.getId(),
                normalizedUsername,
                passwordHash,
                request.displayName(),
                ROLE_MERCHANT_ADMIN,
                STATUS_ACTIVE
        );
        int userRows = sysUserMapper.insert(newUser);
        if (userRows != 1 || newUser.getId() == null || newUser.getId() <= 0) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "创建初始商家管理员失败，商家创建事务已回滚");
        }

        return new BootstrapResult(
                newMerchant.getId(),
                newMerchant.getMerchantCode(),
                newMerchant.getName(),
                STATUS_ACTIVE,
                newUser.getId(),
                normalizedUsername,
                newUser.getDisplayName(),
                ROLE_MERCHANT_ADMIN,
                STATUS_ACTIVE
        );
    }

    private static BootstrapException translateDuplicateKey(DuplicateKeyException ex) {
        String detail = extractConstraintText(ex);
        if (detail.contains("uk_merchant_code") || detail.contains("merchant_code")) {
            return new BootstrapException(BootstrapErrorCode.DUPLICATE_MERCHANT_CODE,
                    "商家编码已存在（唯一约束冲突），事务已回滚");
        }
        if (detail.contains("uk_user_username") || detail.contains("username")) {
            return new BootstrapException(BootstrapErrorCode.DUPLICATE_USERNAME,
                    "管理员用户名已存在（唯一约束冲突），事务已回滚");
        }
        return new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                "发生唯一约束冲突，事务已回滚");
    }

    private static BootstrapException translateIntegrityViolation(DataIntegrityViolationException ex) {
        String detail = extractConstraintText(ex);
        if (detail.contains("uk_merchant_code")) {
            return new BootstrapException(BootstrapErrorCode.DUPLICATE_MERCHANT_CODE,
                    "商家编码已存在（唯一约束冲突），事务已回滚");
        }
        if (detail.contains("uk_user_username")) {
            return new BootstrapException(BootstrapErrorCode.DUPLICATE_USERNAME,
                    "管理员用户名已存在（唯一约束冲突），事务已回滚");
        }
        return new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                "数据库完整性校验拒绝写入，事务已回滚");
    }

    private static String extractConstraintText(Throwable throwable) {
        StringBuilder sb = new StringBuilder();
        Throwable cursor = throwable;
        int depth = 0;
        while (cursor != null && depth < 6) {
            if (cursor instanceof SQLException sqlEx && sqlEx.getMessage() != null) {
                sb.append(' ').append(sqlEx.getMessage().toLowerCase(Locale.ROOT));
            } else if (cursor.getMessage() != null) {
                sb.append(' ').append(cursor.getMessage().toLowerCase(Locale.ROOT));
            }
            cursor = cursor.getCause();
            depth++;
        }
        return sb.toString();
    }
}
