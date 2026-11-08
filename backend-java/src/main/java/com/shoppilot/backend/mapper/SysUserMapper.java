package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.SysUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;

@Mapper
public interface SysUserMapper {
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
}
