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
        try {
            var product = products.findById(merchantId, productId);
            if (product == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            return ProductView.from(product);
        } catch (DataAccessResourceFailureException | TransientDataAccessException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }
}
