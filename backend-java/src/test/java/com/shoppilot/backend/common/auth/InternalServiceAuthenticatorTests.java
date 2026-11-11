package com.shoppilot.backend.common.auth;

import com.shoppilot.backend.common.exception.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.*;

class InternalServiceAuthenticatorTests {
    private final InternalServiceAuthenticator auth=new InternalServiceAuthenticator("test-incoming","test-outgoing");
    @Test void directionsAreIndependentAndNotLogged() {
        auth.verifyIncoming("test-incoming");assertThat(auth.outgoingCredential()).isEqualTo("test-outgoing");
        assertThat(auth.toString()).doesNotContain("test-incoming","test-outgoing");
        assertThatThrownBy(()->auth.verifyIncoming("test-outgoing")).isInstanceOf(BusinessException.class);
    }
    @Test void missingOrEqualCredentialsNeverEnableInternalAccess() {
        for(String[] keys:new String[][]{{"",""},{"same","same"},{"in",""}})
            assertThatThrownBy(()->new InternalServiceAuthenticator(keys[0],keys[1])).isInstanceOf(IllegalArgumentException.class);
    }
    @ParameterizedTest @NullAndEmptySource @ValueSource(strings={" ","\t"})
    void nullEmptyAndBlankKeysFailDuringConstruction(String invalid) {
        assertThatThrownBy(()->new InternalServiceAuthenticator(invalid,"outgoing-secret")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("outgoing-secret");
        assertThatThrownBy(()->new InternalServiceAuthenticator("incoming-secret",invalid)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("incoming-secret");
    }
    @ParameterizedTest @ValueSource(strings={"missing","empty","blank","equal"})
    void springStartupFailsWithoutTwoIndependentKeys(String scenario) {
        var runner=new ApplicationContextRunner().withUserConfiguration(InternalServiceAuthenticator.class);
        if(!scenario.equals("missing")) runner=runner.withPropertyValues("execution.service.incoming-key="+
                (scenario.equals("empty")?"":scenario.equals("blank")?" ":"same"),
                "execution.service.outgoing-key="+(scenario.equals("equal")?"same":"outgoing-secret"));
        runner.run(context->{assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class);
            assertThat(context.getStartupFailure().getMessage()).doesNotContain("outgoing-secret");});
    }
    @Test void configuredEnvironmentDirectionsAllowSpringStartup() {
        new ApplicationContextRunner().withUserConfiguration(InternalServiceAuthenticator.class)
                .withPropertyValues("execution.service.incoming-key=${PYTHON_TO_JAVA_SERVICE_KEY:}",
                        "execution.service.outgoing-key=${JAVA_TO_PYTHON_SERVICE_KEY:}",
                        "PYTHON_TO_JAVA_SERVICE_KEY=unit-incoming","JAVA_TO_PYTHON_SERVICE_KEY=unit-outgoing")
                .run(context->{assertThat(context).hasNotFailed();var bean=context.getBean(InternalServiceAuthenticator.class);
                    bean.verifyIncoming("unit-incoming");assertThat(bean.outgoingCredential()).isEqualTo("unit-outgoing");});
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
