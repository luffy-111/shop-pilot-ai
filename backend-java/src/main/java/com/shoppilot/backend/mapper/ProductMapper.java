package com.shoppilot.backend.mapper;

import com.shoppilot.backend.dto.ProductListQuery;
import com.shoppilot.backend.entity.Product;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ProductMapper {
    String FILTER = """
            WHERE merchant_id = #{merchantId}
            <if test="query.keywordPattern != null">AND name LIKE #{query.keywordPattern} ESCAPE '!'</if>
            <if test="query.sku != null">AND sku = #{query.sku}</if>
            <if test="query.status != null">AND status = #{query.status}</if>
            """;

    @Select({"<script>SELECT COUNT(*) FROM product", FILTER, "</script>"})
    long count(@Param("merchantId") Long merchantId, @Param("query") ProductListQuery query);

    @Select({"<script>SELECT id, merchant_id, sku, name, price, status, created_at, updated_at FROM product", FILTER,
            "ORDER BY created_at DESC, id DESC LIMIT #{query.pageSize} OFFSET #{offset}</script>"})
    List<Product> findPage(@Param("merchantId") Long merchantId, @Param("query") ProductListQuery query,
                           @Param("offset") long offset);

    @Select("""
            SELECT id, merchant_id, sku, name, price, status, created_at, updated_at FROM product
            WHERE merchant_id = #{merchantId} AND id = #{productId}
            """)
    Product findById(@Param("merchantId") Long merchantId, @Param("productId") Long productId);

    @Select("""
            SELECT id, merchant_id, sku, name, price, status, created_at, updated_at FROM product
            WHERE merchant_id = #{merchantId} AND sku = #{sku}
              AND CAST(sku AS BINARY) = CAST(#{sku} AS BINARY)
            """)
    Product findBySku(@Param("merchantId") Long merchantId, @Param("sku") String sku);
}
