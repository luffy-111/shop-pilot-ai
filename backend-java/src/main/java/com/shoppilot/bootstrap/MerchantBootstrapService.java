package com.shoppilot.bootstrap;

import com.shoppilot.backend.entity.Merchant;
import com.shoppilot.backend.entity.SysUser;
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
import java.util.Objects;

/**
 * 生产环境一次性双管理员初始化服务（Merchant + MERCHANT_ADMIN + SYSTEM_ADMIN）。
 * <p>
 * 强制顺序：输入参数校验 → 获取专用连接级 MySQL 命名锁 → 开启 REQUIRES_NEW 事务 →
 * 检查 merchant 与 sys_user 均为空 → 创建 ACTIVE 商家 → 创建 ACTIVE MERCHANT_ADMIN（绑定 merchant_id）→
 * 创建 ACTIVE SYSTEM_ADMIN（merchant_id 为 NULL）→ 事务内回查校验三条记录 →
 * 事务提交 → 释放命名锁 → 仅在提交成功后返回结果。
 */
public class MerchantBootstrapService {
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String ROLE_MERCHANT_ADMIN = "MERCHANT_ADMIN";
    public static final String ROLE_SYSTEM_ADMIN = "SYSTEM_ADMIN";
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
     * 执行生产一次性双管理员初始化；仅在 merchant 与 sys_user 均为空时允许原子创建三条记录。
     */
    public BootstrapResult bootstrap(BootstrapRequest request) {
        if (request == null) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, "初始化请求不能为空");
        }
        BootstrapRequest.NormalizedUsernames usernames = request.validateAndNormalizeUsernames();

        // 命名锁必须在外层包裹整个 TransactionTemplate，确保锁覆盖完整 COMMIT / ROLLBACK。
        try (BootstrapLockManager.LockHandle ignored = lockManager.acquire(lockTimeoutSeconds)) {
            BootstrapResult result = executeBootstrapTransaction(request, usernames, true);
            log.info("生产一次性初始化提交成功: merchantId={}, merchantCode={}, merchantAdminId={}, merchantAdmin={}, systemAdminId={}, systemAdmin={}",
                    result.merchantId(), result.merchantCode(),
                    result.merchantAdminUserId(), result.merchantAdminUsername(),
                    result.systemAdminUserId(), result.systemAdminUsername());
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
        BootstrapRequest.NormalizedUsernames usernames = request.validateAndNormalizeUsernames();
        return executeBootstrapTransaction(request, usernames, false);
    }

    private BootstrapResult executeBootstrapTransaction(BootstrapRequest request,
                                                        BootstrapRequest.NormalizedUsernames usernames,
                                                        boolean requireEmptyTables) {
        try {
            BootstrapResult result = transactions.execute(status -> {
                if (requireEmptyTables) {
                    assertTablesEmpty();
                }
                return insertAndVerifyAllEntities(request, usernames);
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

    private BootstrapResult insertAndVerifyAllEntities(BootstrapRequest request,
                                                       BootstrapRequest.NormalizedUsernames usernames) {
        // 1. 创建 ACTIVE 商家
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

        // 2. 创建 ACTIVE MERCHANT_ADMIN，绑定新创建的 merchant.id（复用 BCryptPasswordEncoder(12)）
        String merchantAdminHash = encodeOrThrow(request.merchantAdminRawPassword(), "商户管理员");
        var merchantAdmin = new SysUserMapper.NewUser(
                newMerchant.getId(),
                usernames.merchantAdminUsername(),
                merchantAdminHash,
                request.merchantAdminDisplayName(),
                ROLE_MERCHANT_ADMIN,
                STATUS_ACTIVE
        );
        int merchantAdminRows = sysUserMapper.insert(merchantAdmin);
        if (merchantAdminRows != 1 || merchantAdmin.getId() == null || merchantAdmin.getId() <= 0) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "创建初始商户管理员失败，事务已整体回滚");
        }

        // 3. 创建 ACTIVE SYSTEM_ADMIN，merchant_id 必须为 NULL（使用独立密码与独立随机盐）
        String systemAdminHash = encodeOrThrow(request.systemAdminRawPassword(), "平台超级管理员");
        var systemAdmin = new SysUserMapper.NewUser(
                null,
                usernames.systemAdminUsername(),
                systemAdminHash,
                request.systemAdminDisplayName(),
                ROLE_SYSTEM_ADMIN,
                STATUS_ACTIVE
        );
        int systemAdminRows = sysUserMapper.insert(systemAdmin);
        if (systemAdminRows != 1 || systemAdmin.getId() == null || systemAdmin.getId() <= 0) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "创建初始平台超级管理员失败，事务已整体回滚");
        }

        // 4. 在提交前于同一事务内回查并核验全部三条记录，确保关联关系、角色与状态完全一致
        verifyPersistedRecords(
                newMerchant.getId(),
                request.merchantCode(),
                merchantAdmin.getId(),
                usernames.merchantAdminUsername(),
                systemAdmin.getId(),
                usernames.systemAdminUsername()
        );

        return new BootstrapResult(
                newMerchant.getId(),
                newMerchant.getMerchantCode(),
                newMerchant.getName(),
                STATUS_ACTIVE,
                merchantAdmin.getId(),
                usernames.merchantAdminUsername(),
                merchantAdmin.getDisplayName(),
                ROLE_MERCHANT_ADMIN,
                STATUS_ACTIVE,
                systemAdmin.getId(),
                usernames.systemAdminUsername(),
                systemAdmin.getDisplayName(),
                ROLE_SYSTEM_ADMIN,
                STATUS_ACTIVE
        );
    }

    private String encodeOrThrow(String rawPassword, String label) {
        String hash = passwordEncoder.encode(rawPassword);
        if (hash == null || hash.isBlank()) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "生成" + label + "密码哈希失败，事务已回滚");
        }
        return hash;
    }

    private void verifyPersistedRecords(Long merchantId,
                                        String expectedMerchantCode,
                                        Long merchantAdminId,
                                        String expectedMerchantAdminUsername,
                                        Long systemAdminId,
                                        String expectedSystemAdminUsername) {
        Merchant persistedMerchant = merchantMapper.findById(merchantId);
        if (persistedMerchant == null
                || !Objects.equals(persistedMerchant.id(), merchantId)
                || !expectedMerchantCode.equals(persistedMerchant.merchantCode())
                || !STATUS_ACTIVE.equals(persistedMerchant.status())) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "事务内回查商家记录校验失败，事务已整体回滚");
        }

        SysUser persistedMerchantAdmin = sysUserMapper.findByUsername(expectedMerchantAdminUsername);
        if (persistedMerchantAdmin == null
                || !Objects.equals(persistedMerchantAdmin.id(), merchantAdminId)
                || !Objects.equals(persistedMerchantAdmin.merchantId(), merchantId)
                || !ROLE_MERCHANT_ADMIN.equals(persistedMerchantAdmin.role())
                || !STATUS_ACTIVE.equals(persistedMerchantAdmin.status())
                || !STATUS_ACTIVE.equals(persistedMerchantAdmin.merchantStatus())) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "事务内回查商户管理员记录校验失败，事务已整体回滚");
        }

        SysUser persistedSystemAdmin = sysUserMapper.findByUsername(expectedSystemAdminUsername);
        if (persistedSystemAdmin == null
                || !Objects.equals(persistedSystemAdmin.id(), systemAdminId)
                || persistedSystemAdmin.merchantId() != null
                || !ROLE_SYSTEM_ADMIN.equals(persistedSystemAdmin.role())
                || !STATUS_ACTIVE.equals(persistedSystemAdmin.status())) {
            throw new BootstrapException(BootstrapErrorCode.PERSISTENCE_FAILED,
                    "事务内回查平台超级管理员记录校验失败，事务已整体回滚");
        }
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
