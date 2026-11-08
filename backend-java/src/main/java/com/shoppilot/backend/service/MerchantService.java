package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.MerchantMapper;
import com.shoppilot.backend.vo.MerchantView;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;

@Service
public class MerchantService {
    private final MerchantMapper merchants;

    public MerchantService(MerchantMapper merchants) {
        this.merchants = merchants;
    }

    public MerchantView current(Long merchantId) {
        try {
            var merchant = merchants.findById(merchantId);
            if (merchant == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            if (!"ACTIVE".equals(merchant.status())) throw new BusinessException(ErrorCode.ACCOUNT_DISABLED);
            return MerchantView.from(merchant);
        } catch (DataAccessResourceFailureException | TransientDataAccessException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }
}
