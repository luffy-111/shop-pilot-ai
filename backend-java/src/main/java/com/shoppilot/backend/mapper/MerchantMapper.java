package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.Merchant;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MerchantMapper {
    @Select("SELECT id, merchant_code, name, status, created_at, updated_at FROM merchant WHERE id = #{id}")
    Merchant findById(Long id);

    @Options(timeout = 5)
    @Select("SELECT COUNT(*) FROM merchant")
    long countAll();

    @Options(useGeneratedKeys = true, keyProperty = "id", timeout = 5)
    @Insert("""
            INSERT INTO merchant (merchant_code, name, status)
            VALUES (#{merchantCode}, #{name}, #{status})
            """)
    int insert(NewMerchant merchant);

    /** 受控初始化写入参数；仅用于 MyBatis 回填自增主键。 */
    final class NewMerchant {
        private Long id;
        private final String merchantCode;
        private final String name;
        private final String status;

        public NewMerchant(String merchantCode, String name, String status) {
            this.merchantCode = merchantCode;
            this.name = name;
            this.status = status;
        }

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getMerchantCode() {
            return merchantCode;
        }

        public String getName() {
            return name;
        }

        public String getStatus() {
            return status;
        }

        @Override
        public String toString() {
            return "NewMerchant[id=" + id + ", merchantCode=" + merchantCode + ", status=" + status + "]";
        }
    }
}
