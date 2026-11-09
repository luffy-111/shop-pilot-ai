package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.CreateConversationRequest;
import com.shoppilot.backend.dto.ConversationListQuery;
import com.shoppilot.backend.dto.MessageListQuery;
import com.shoppilot.backend.service.ConversationService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.vo.ConversationView;
import com.shoppilot.backend.vo.UserView;
import com.shoppilot.backend.vo.PageView;
import com.shoppilot.backend.vo.MessageHistoryView;
import com.shoppilot.backend.vo.MessageView;
import com.shoppilot.backend.vo.SourceView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ConversationControllerTests {
    private static final String PATH = "/api/v1/conversations";
    private static final String MESSAGES = PATH + "/701/messages";
    private static final String TOKEN = "A".repeat(43);
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean ConversationService conversations;

    @BeforeEach
    void initialize() {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(new UserView("101", "1", "demo", "用户", "MERCHANT_ADMIN", "ACTIVE")));
        when(conversations.create(eq(1L), eq(101L), any())).thenAnswer(call -> new ConversationView("701",
                ((CreateConversationRequest) call.getArgument(2)).normalizedTitle(), "2026-11-09T02:00:00.123Z", "2026-11-09T02:00:00.123Z"));
        when(conversations.list(eq(1L), eq(101L), any())).thenAnswer(call -> {
            ConversationListQuery query = call.getArgument(2);
            return new PageView<>(List.of(new ConversationView("701", null,
                    "2026-11-09T02:00:00.123Z", "2026-11-09T03:00:00.456Z")), query.page(), query.pageSize(), "1");
        });
        when(conversations.messages(eq(1L), eq(101L), eq(701L), any())).thenAnswer(call -> {
            MessageListQuery query = call.getArgument(3);
            return new MessageHistoryView(List.of(), query.pageSize(), false, null);
        });
    }

    @Test
    void messageCursorResponseUsesFourFieldsAndEightFieldMessagesWithProjectedSources() throws Exception {
        var user = new MessageView("901", "801", "46", "USER", "  问题😀\n  ", "COMPLETE", null, "2026-11-09T02:00:00.123Z");
        var assistant = new MessageView("902", "801", "47", "ASSISTANT", "部分回复", "PARTIAL",
                List.of(new SourceView("1001", "1001-1", "历史文件.md", null, null)), "2026-11-09T02:00:00.123Z");
        doReturn(new MessageHistoryView(List.of(user, assistant), 20, true, "46"))
                .when(conversations).messages(1L, 101L, 701L, new MessageListQuery(20, null));
        var response = mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN)
                        .header("X-Merchant-ID", "999").header("X-User-ID", "888"))
                .andExpect(status().isOk()).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(envelope.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = envelope.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("items", "page_size", "has_more", "next_before_seq_no");
        assertThat(data.get("page_size").isIntegralNumber()).isTrue();
        assertThat(data.get("has_more").isBoolean()).isTrue();
        assertThat(data.get("next_before_seq_no").asString()).isEqualTo("46");
        var first = data.get("items").get(0);
        assertThat(first.propertyNames()).containsExactlyInAnyOrder("id", "execution_id", "seq_no", "role", "content", "status", "sources", "created_at");
        assertThat(first.get("id").isString()).isTrue();
        assertThat(first.get("execution_id").isString()).isTrue();
        assertThat(first.get("seq_no").isString()).isTrue();
        assertThat(first.get("content").asString()).isEqualTo(user.content());
        assertThat(first.get("sources").isNull()).isTrue();
        var source = data.get("items").get(1).get("sources").get(0);
        assertThat(source.propertyNames()).containsExactlyInAnyOrder("document_id", "chunk_id", "original_filename", "page", "heading");
        assertThat(source.get("page").isNull()).isTrue();
        assertThat(source.get("heading").isNull()).isTrue();
        verify(conversations).messages(1L, 101L, 701L, new MessageListQuery(20, null));
        verifyNoMoreInteractions(conversations);
    }

    @Test
    void emptyHistoryKeepsNullCursorAndExplicitPageSize() throws Exception {
        mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN).param("page_size", "100").param("before_seq_no", "46"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(jsonPath("$.data.has_more").value(false)).andExpect(jsonPath("$.data.page_size").value(100))
                .andExpect(jsonPath("$.data.next_before_seq_no").value(org.hamcrest.Matchers.nullValue()));
        verify(conversations).messages(1L, 101L, 701L, new MessageListQuery(100, 46L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "+1", "01", "1.0", "abc", "9223372036854775808"})
    void invalidMessageConversationIdNeverReachesService(String id) throws Exception {
        mvc.perform(get(PATH + "/" + id + "/messages").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @CsvSource({"page_size,0", "page_size,101", "page_size,-1", "page_size,''", "page_size,1.0", "page_size,2147483648",
            "before_seq_no,0", "before_seq_no,01", "before_seq_no,+1", "before_seq_no,''", "before_seq_no,1.0", "before_seq_no,9223372036854775808"})
    void invalidHistoryQueryNeverReachesService(String name, String value) throws Exception {
        mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN).param(name, value))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"page", "offset", "sort", "merchant_id", "user_id", "status", "execution_id"})
    void unsupportedHistoryQueryCannotSwitchProtocolOrIdentity(String name) throws Exception {
        mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN).param(name, "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"page_size", "before_seq_no"})
    void duplicateHistoryQueryAndNonemptyGetBodyAreRejected(String name) throws Exception {
        mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN).param(name, "1", "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @Test
    void historyRetainsExistingAuthenticationAndProtocolErrors() throws Exception {
        mvc.perform(get(MESSAGES)).andExpect(status().isUnauthorized());
        mvc.perform(post(MESSAGES).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN).accept("application/xml"))
                .andExpect(status().isNotAcceptable()).andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
        doReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE"))).when(authentication).authenticate(TOKEN);
        mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(conversations);
    }

    @Test
    void historyKeeps404503And500WithoutExposingInternalData() throws Exception {
        for (ErrorCode code : List.of(ErrorCode.RESOURCE_NOT_FOUND, ErrorCode.DATA_SERVICE_UNAVAILABLE, ErrorCode.INTERNAL_ERROR)) {
            doThrow(new BusinessException(code)).when(conversations).messages(any(), any(), any(), any());
            mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN)).andExpect(status().is(code.getStatus().value()))
                    .andExpect(jsonPath("$.code").value(code.getCode())).andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        }
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(authentication).authenticate(TOKEN);
        mvc.perform(get(MESSAGES).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }

    @Test
    void lists200WithExistingEnvelopeMetadataTypesAndTrustedIdentity() throws Exception {
        var response = mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN)
                        .header("X-Merchant-ID", "999").header("X-User-ID", "888"))
                .andExpect(status().isOk()).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(envelope.get("code").asString()).isEqualTo("OK");
        assertThat(envelope.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = envelope.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("items", "page", "page_size", "total");
        assertThat(data.get("page").isIntegralNumber()).isTrue();
        assertThat(data.get("page").asInt()).isEqualTo(1);
        assertThat(data.get("page_size").asInt()).isEqualTo(20);
        assertThat(data.get("total").isString()).isTrue();
        var item = data.get("items").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "title", "created_at", "updated_at");
        assertThat(item.get("id").isString()).isTrue();
        assertThat(item.get("title").isNull()).isTrue();
        assertThat(item.get("created_at").asString()).isEqualTo("2026-11-09T02:00:00.123Z");
        assertThat(item.get("updated_at").asString()).isEqualTo("2026-11-09T03:00:00.456Z");
        verify(conversations).list(1L, 101L, new ConversationListQuery(1, 20));
        verify(conversations, never()).create(any(), any(), any());
    }

    @Test
    void customPagingAndExistingIntegerSyntaxAreAccepted() throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("page", "+02").param("page_size", "050"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.page_size").value(50));
        verify(conversations).list(1L, 101L, new ConversationListQuery(2, 50));
    }

    @ParameterizedTest
    @CsvSource({"page,0", "page,-1", "page,10001", "page,abc", "page,2147483648", "page,''",
            "page_size,0", "page_size,101", "page_size,-1", "page_size,1.5", "page_size,2147483648", "page_size,''"})
    void invalidPagingNeverReachesService(String name, String value) throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param(name, value))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant_id", "user_id", "sort", "title", "keyword", "status"})
    void unknownAndIdentityQueriesAreRejected(String name) throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param(name, "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"page", "page_size"})
    void repeatedQueryIsRejectedEvenIfTheValuesAreEqual(String name) throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param(name, "1", "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", " ", "merchant_id=1"})
    void getBodyIsRejectedWithoutRequiringAContentType(String body) throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @Test
    void listPreservesAuthenticationAndMerchantPermissions() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        doThrow(new BusinessException(ErrorCode.ACCOUNT_DISABLED)).when(authentication).authenticate(TOKEN);
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        doReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE"))).when(authentication).authenticate(TOKEN);
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(conversations);
    }

    @Test
    void listFailuresKeepTheir503Or500CodesAndNeverReturnPartialData() throws Exception {
        doThrow(new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE)).when(conversations).list(any(), any(), any());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE")).andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        doThrow(new IllegalStateException("查询程序错误")).when(conversations).list(any(), any(), any());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(authentication).authenticate(TOKEN);
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }

    @Test
    void listRetainsJsonAcceptNegotiation() throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).accept("application/xml"))
                .andExpect(status().isNotAcceptable()).andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"title\":null}", "{\"title\":\"  本周经营分析  \"}"})
    void creates201WithOnlyFourDataFieldsAndTrustedPrincipal(String body) throws Exception {
        var response = mvc.perform(post(PATH).contentType("application/json").content(body)
                        .header("Authorization", "Bearer " + TOKEN).header("X-Merchant-ID", "999").header("X-User-ID", "888"))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(envelope.get("code").asString()).isEqualTo("OK");
        assertThat(envelope.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = envelope.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("id", "title", "created_at", "updated_at");
        assertThat(data.get("id").isString()).isTrue();
        assertThat(data.get("created_at").asString()).isEqualTo("2026-11-09T02:00:00.123Z");
        if (body.contains("本周")) assertThat(data.get("title").asString()).isEqualTo("本周经营分析");
        else assertThat(data.get("title").isNull()).isTrue();
        verify(conversations).create(eq(1L), eq(101L), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "[{}]", "\"标题\"", "123", "true", "{", "{\"title\":12}",
            "{\"title\":true}", "{\"title\":[]}", "{\"title\":{}}", "{\"unknown\":1}",
            "{\"merchant_id\":2}", "{\"user_id\":2}", "{\"id\":2}", "{\"next_message_seq\":2}"})
    void rejectsMissingMalformedScalarAndForbiddenFieldsBeforeService(String body) throws Exception {
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "merchant_id", "user_id", "page"})
    void rejectsAnyQuery(String field) throws Exception {
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}").param(field, "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @Test
    void retains405406415Protocol() throws Exception {
        mvc.perform(put(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").accept("application/xml").content("{}"))
                .andExpect(status().isNotAcceptable()).andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("text/plain").content("{}"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("REQUEST_MEDIA_TYPE_UNSUPPORTED"));
        verifyNoInteractions(conversations);
    }

    @Test
    void authenticationAndAdminFailuresDoNotCreateAnyConversation() throws Exception {
        mvc.perform(post(PATH).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        doThrow(new BusinessException(ErrorCode.AUTH_REQUIRED)).when(authentication).authenticate(TOKEN);
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        doReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE"))).when(authentication).authenticate(TOKEN);
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(conversations);
    }

    @Test
    void databaseRedisAndUnknownFailuresNeverReturn201() throws Exception {
        doThrow(new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE)).when(conversations).create(any(), any(), any());
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
        doThrow(new IllegalStateException("内部错误")).when(conversations).create(any(), any(), any());
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(authentication).authenticate(TOKEN);
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }
}
