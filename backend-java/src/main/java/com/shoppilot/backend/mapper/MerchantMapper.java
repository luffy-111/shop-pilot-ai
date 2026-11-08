package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.Merchant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MerchantMapper {
    @Select("SELECT id, merchant_code, name, status, created_at, updated_at FROM merchant WHERE id = #{id}")
    Merchant findById(Long id);
}
