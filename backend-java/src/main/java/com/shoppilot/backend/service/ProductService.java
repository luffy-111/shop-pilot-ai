package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.ProductListQuery;
import com.shoppilot.backend.mapper.ProductMapper;
import com.shoppilot.backend.vo.PageView;
import com.shoppilot.backend.vo.ProductView;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
public class ProductService {
    private final ProductMapper products;

    public ProductService(ProductMapper products) {
        this.products = products;
    }

    public PageView<ProductView> list(Long merchantId, ProductListQuery query) {
        try {
            long total = products.count(merchantId, query);
            long offset = (query.page() - 1L) * query.pageSize();
            var items = products.findPage(merchantId, query, offset).stream().map(ProductView::from).toList();
            return new PageView<>(items, query.page(), query.pageSize(), Long.toString(total));
        } catch (DataAccessResourceFailureException | TransientDataAccessException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    public ProductView detail(Long merchantId, Long productId) {
        return findDetailById(merchantId, productId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    /** 按商家与商品 ID 只读查询详情；不存在或跨商家统一返回 empty，不泄露存在性。 */
    public Optional<ProductView> findDetailById(Long merchantId, Long productId) {
        try {
            var product = products.findById(merchantId, productId);
            return product == null ? Optional.empty() : Optional.of(ProductView.from(product));
        } catch (DataAccessResourceFailureException | TransientDataAccessException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    /** 按商家与 SKU 精确只读查询详情；强制商家隔离，不泄露跨商家存在性。 */
    public Optional<ProductView> findDetailBySku(Long merchantId, String sku) {
        try {
            var product = products.findBySku(merchantId, sku);
            return product == null ? Optional.empty() : Optional.of(ProductView.from(product));
        } catch (DataAccessResourceFailureException | TransientDataAccessException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }
}
