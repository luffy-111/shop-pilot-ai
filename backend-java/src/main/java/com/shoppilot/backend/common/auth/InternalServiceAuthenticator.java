package com.shoppilot.backend.common.auth;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/** 服务凭据只证明调用方身份，不能替代租户和执行授权。 */
@Component
public class InternalServiceAuthenticator {
    private static final Map<String, String> TOOL_ACTIONS = Map.of(
            "get_sales_summary", "sales.read",
            "get_top_products", "products.top.read",
            "get_refund_summary", "refunds.read",
            "list_products", "products.read",
            "get_product_detail", "products.read",
            "list_orders", "orders.read",
            "get_order_detail", "orders.read");
    private final String incoming;
    private final String outgoing;

    public InternalServiceAuthenticator(@Value("${execution.service.incoming-key:}") String incoming,
                                        @Value("${execution.service.outgoing-key:}") String outgoing) {
        this.incoming = incoming; this.outgoing = outgoing;
        requireConfigured();
    }

    public void verifyIncoming(String supplied) {
        requireConfigured();
        if (supplied == null || !MessageDigest.isEqual(incoming.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(ErrorCode.SERVICE_AUTH_FAILED);
        }
    }
    public String outgoingCredential() { requireConfigured(); return outgoing; }
    public String actionForTool(String tool) {
        String action = tool == null ? null : TOOL_ACTIONS.get(tool);
        if (action == null) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        return action;
    }
    private void requireConfigured() {
        if (incoming == null || outgoing == null || incoming.isBlank() || outgoing.isBlank() || incoming.equals(outgoing)) {
            throw new IllegalArgumentException("内部服务认证需要两个独立且非空的密钥");
        }
    }
    @Override public String toString() { return "InternalServiceAuthenticator[凭据已脱敏]"; }
}
