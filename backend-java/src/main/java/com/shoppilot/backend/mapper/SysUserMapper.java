package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.SysUser;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;

@Mapper
public interface SysUserMapper {
    @Select("SELECT COUNT(*) FROM merchant WHERE id = #{id} AND merchant_code = 'SHOPPILOT_DEMO'")
    int countDemoMerchant(Long id);

    @Select("""
            SELECT u.id, u.merchant_id, u.username, u.password_hash,
                   u.display_name, u.role, u.status, m.status AS merchant_status
            FROM sys_user u LEFT JOIN merchant m ON m.id = u.merchant_id
            WHERE u.username = #{username}
            """)
    SysUser findByUsername(String username);

    @Select("""
            SELECT u.id, u.merchant_id, u.username, NULL AS password_hash,
                   u.display_name, u.role, u.status, m.status AS merchant_status
            FROM sys_user u LEFT JOIN merchant m ON m.id = u.merchant_id
            WHERE u.id = #{id}
            """)
    SysUser findById(Long id);

    @Update("""
            UPDATE sys_user u LEFT JOIN merchant m ON m.id = u.merchant_id
            SET u.last_login_at = GREATEST(COALESCE(u.last_login_at,
                #{at,javaType=java.time.Instant,jdbcType=TIMESTAMP}),
                #{at,javaType=java.time.Instant,jdbcType=TIMESTAMP})
            WHERE u.id = #{user.id} AND u.status = 'ACTIVE'
              AND u.role = #{user.role} AND u.password_hash = #{user.passwordHash}
              AND u.merchant_id <=> #{user.merchantId,jdbcType=BIGINT}
              AND ((u.role = 'SYSTEM_ADMIN' AND u.merchant_id IS NULL)
                OR (u.role = 'MERCHANT_ADMIN' AND m.status = 'ACTIVE'))
            """)
    int updateLastLoginAt(@Param("user") SysUser user, @Param("at") Instant at);

    @Options(timeout = 5)
    @Select("SELECT COUNT(*) FROM sys_user")
    long countAll();

    @Options(useGeneratedKeys = true, keyProperty = "id", timeout = 5)
    @Insert("""
            INSERT INTO sys_user (merchant_id, username, password_hash, display_name, role, status)
            VALUES (#{merchantId}, #{username}, #{passwordHash}, #{displayName}, #{role}, #{status})
            """)
    int insert(NewUser user);

    /** 受控初始化写入参数；toString 严格脱敏，禁止暴露密码哈希。 */
    final class NewUser {
        private Long id;
        private final Long merchantId;
        private final String username;
        private final String passwordHash;
        private final String displayName;
        private final String role;
        private final String status;

        public NewUser(Long merchantId, String username, String passwordHash,
                       String displayName, String role, String status) {
            this.merchantId = merchantId;
            this.username = username;
            this.passwordHash = passwordHash;
            this.displayName = displayName;
            this.role = role;
            this.status = status;
        }

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public Long getMerchantId() {
            return merchantId;
        }

        public String getUsername() {
            return username;
        }

        public String getPasswordHash() {
            return passwordHash;
        }

        public String getDisplayName() {
            return displayName;
        }

        public String getRole() {
            return role;
        }

        public String getStatus() {
            return status;
        }

        @Override
        public String toString() {
            return "NewUser[id=" + id + ", merchantId=" + merchantId + ", username=" + username
                    + ", passwordHash=[已脱敏], role=" + role + ", status=" + status + "]";
        }
    }
}
