package com.shoppilot.backend.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.common.web.StrictStringDeserializer;
import com.shoppilot.backend.service.KnowledgeIndexGrants;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.Collections;
import java.util.Map;

@RestController
@ConditionalOnProperty(name = "knowledge.index.enabled", havingValue = "true")
public class InternalIndexContextController {
    private final InternalServiceAuthenticator authentication;
    private final KnowledgeIndexGrants grants;

    public InternalIndexContextController(InternalServiceAuthenticator authentication, KnowledgeIndexGrants grants) {
        this.authentication = authentication;
        this.grants = grants;
    }

    @PostMapping(value = "/internal/v1/agent/context", headers = "X-ShopPilot-Index-Context=1",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<Map<String, Object>> context(@RequestBody Request body,
            HttpServletRequest request, HttpServletResponse response) {
        authentication.verifyIncoming(single(request, "X-Service-Key", ErrorCode.SERVICE_AUTH_FAILED));
        if (!request.getParameterMap().isEmpty() || body.indexAttempt() == null
                || !body.indexAttempt().isIntegralNumber() || !body.indexAttempt().canConvertToLong()
                || body.indexAttempt().longValue() < 1 || body.indexAttempt().longValue() > KnowledgeIndexGrants.MAX_ATTEMPT) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if (!"INDEX".equals(body.purpose())) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        String id = single(request, "X-Request-ID", ErrorCode.PARAM_INVALID);
        var data = grants.context(single(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID),
                ReadRequest.positiveId(body.documentId()), body.indexAttempt().longValue(), id);
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, id);
        return ApiResponse.success(data, id);
    }

    private static String single(HttpServletRequest request, String name, ErrorCode error) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(error);
        return values.get(0);
    }

    public record Request(@JsonDeserialize(using = StrictStringDeserializer.class) String purpose,
                          @JsonProperty("document_id") @JsonDeserialize(using = StrictStringDeserializer.class) String documentId,
                          @JsonProperty("index_attempt") JsonNode indexAttempt) { }
}
