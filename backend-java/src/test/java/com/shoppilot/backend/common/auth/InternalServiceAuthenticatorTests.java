package com.shoppilot.backend.common.auth;

import com.shoppilot.backend.common.exception.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class InternalServiceAuthenticatorTests {
    private final InternalServiceAuthenticator auth=new InternalServiceAuthenticator("test-incoming","test-outgoing");
    @Test void directionsAreIndependentAndNotLogged() {
        auth.verifyIncoming("test-incoming");assertThat(auth.outgoingCredential()).isEqualTo("test-outgoing");
        assertThat(auth.toString()).doesNotContain("test-incoming","test-outgoing");
        assertThatThrownBy(()->auth.verifyIncoming("test-outgoing")).isInstanceOf(BusinessException.class);
    }
    @Test void missingOrEqualCredentialsNeverEnableInternalAccess() {
        for(var a:new InternalServiceAuthenticator[]{new InternalServiceAuthenticator("",""),new InternalServiceAuthenticator("same","same"),new InternalServiceAuthenticator("in","")})
            assertThatThrownBy(()->a.verifyIncoming("in")).isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(ErrorCode.SERVICE_AUTH_FAILED));
    }
    @ParameterizedTest @ValueSource(strings={"http://example.invalid","sql.execute","search_store_knowledge","unknown"})
    void arbitraryToolsAndUrlsHaveNoAction(String tool) {
        assertThatThrownBy(()->auth.actionForTool(tool)).isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(ErrorCode.EXECUTION_SCOPE_DENIED));
    }
    @Test void onlyThreeBusinessToolsAreMapped() {
        assertThat(auth.actionForTool("get_sales_summary")).isEqualTo("sales.read");
        assertThat(auth.actionForTool("get_top_products")).isEqualTo("products.top.read");
        assertThat(auth.actionForTool("get_refund_summary")).isEqualTo("refunds.read");
    }
}
