package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.AgentStreamRequest;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentStreamRequestFactoryTests {
    static final String REQUEST_ID = "11111111-1111-1111-1111-111111111111";
    final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    final JsonMapper json = JsonMapper.builder().build();
    final AgentStreamRequestFactory factory = new AgentStreamRequestFactory(executions, messages, json);
    final ExecutionIdentity identity = AgentExecutionServiceTests.identity();
    final AgentFinishService.ExecutionScope scope = new AgentFinishService.ExecutionScope(701L, 801L, REQUEST_ID);
    AgentExecution row;
    ChatMessage user;

    @BeforeEach void setup() {
        row = AgentExecutionServiceTests.row();
        row.setDeadlineAt(Instant.parse("2026-11-14T02:03:00.123Z"));
        user = user(1L, 701L, 801L, 1000L, "USER", "  原文e\u0301😀\n", "COMPLETE");
        when(executions.findOwned(1L, 101L, 701L, 801L)).thenReturn(row);
        when(messages.findRole(1L, 701L, 801L, "USER")).thenReturn(user);
        history(List.of());
    }

    @Test void bindsDatabaseQuestionAndOriginalRequestIdAndKeepsSerializedBytesImmutable() {
        row.setResolvedContext("{\"unverified\":true}");
        var prepared = factory.create(identity, scope);
        assertThat(prepared.requestId()).isEqualTo(REQUEST_ID);
        assertThat(prepared.request().question()).isSameAs(user.content());
        assertThat(prepared.request().resolvedContext()).isNull();
        assertThat(prepared.request().deadlineAt()).isEqualTo("2026-11-14T02:03:00.123Z");
        byte[] copy = prepared.body(); copy[0] = 0;
        assertThat(prepared.body()[0]).isEqualTo((byte) '{');
        assertThat(prepared.body()).isEqualTo(json.writeValueAsBytes(prepared.request()));
        assertThat(prepared.toString()).doesNotContain("原文", "unverified", "e\u0301");
        verify(executions).findOwned(1L, 101L, 701L, 801L);
        verify(messages).findRole(1L, 701L, 801L, "USER");
        verify(messages).findHistoryRounds(1L, 101L, 701L, 801L, 1000L, 32768, 10);
        verifyNoMoreInteractions(executions, messages);
    }

    @ParameterizedTest @ValueSource(strings={"merchant","user","conversation","execution","request","source","status","deadline"})
    void rejectsExecutionBindingMismatchBeforeReadingMessages(String field) {
        switch (field) {
            case "merchant" -> row.setMerchantId(2L);
            case "user" -> row.setUserId(102L);
            case "conversation" -> row.setConversationId(702L);
            case "execution" -> row.setId(802L);
            case "request" -> row.setRequestId("22222222-2222-2222-2222-222222222222");
            case "source" -> row.setExecutionSource(null);
            case "status" -> row.setStatus("SUCCEEDED");
            default -> row.setDeadlineAt(null);
        }
        expect(() -> factory.create(identity, scope), ErrorCode.EXECUTION_SCOPE_DENIED);
        verifyNoInteractions(messages);
    }

    @ParameterizedTest @ValueSource(strings={"missing","merchant","conversation","execution","role","status","sequence","content"})
    void rejectsUserMessageOutsideOriginalExecution(String field) {
        ChatMessage changed = switch (field) {
            case "missing" -> null;
            case "merchant" -> user(2L,701L,801L,1000L,"USER","x","COMPLETE");
            case "conversation" -> user(1L,702L,801L,1000L,"USER","x","COMPLETE");
            case "execution" -> user(1L,701L,802L,1000L,"USER","x","COMPLETE");
            case "role" -> user(1L,701L,801L,1000L,"ASSISTANT","x","COMPLETE");
            case "status" -> user(1L,701L,801L,1000L,"USER","x","PARTIAL");
            case "sequence" -> user(1L,701L,801L,0L,"USER","x","COMPLETE");
            default -> user(1L,701L,801L,1000L,"USER",null,"COMPLETE");
        };
        when(messages.findRole(1L,701L,801L,"USER")).thenReturn(changed);
        expect(() -> factory.create(identity, scope), ErrorCode.EXECUTION_SCOPE_DENIED);
        verify(messages, never()).findHistoryRounds(any(),any(),any(),any(),any(),anyInt(),anyInt());
    }

    @ParameterizedTest @ValueSource(strings={"oversize","surrogate","blank"})
    void defensivelyRejectsInvalidPersistedQuestionWithoutChangingIt(String kind) {
        String text=switch(kind){case "oversize"->"中".repeat(5462);case "surrogate"->"a\uD800";default->" \n";};
        when(messages.findRole(1L,701L,801L,"USER")).thenReturn(user(1L,701L,801L,1000L,"USER",text,"COMPLETE"));
        expect(() -> factory.create(identity,scope),ErrorCode.PARAM_INVALID);
        verify(messages, never()).findHistoryRounds(any(),any(),any(),any(),any(),anyInt(),anyInt());
        verify(executions, never()).insert(any());
        verify(messages, never()).insert(any());
    }

    @Test void preservesRecentWholeRoundsInChronologicalOrderIncludingUnicode() {
        history(List.of(round(3,"新问题😀","新回答中"),round(2,"旧问题\n","旧回答e\u0301")));
        assertThat(factory.create(identity,scope).request().history()).containsExactly(
                new AgentStreamRequest.HistoryMessage("USER","旧问题\n"),new AgentStreamRequest.HistoryMessage("ASSISTANT","旧回答e\u0301"),
                new AgentStreamRequest.HistoryMessage("USER","新问题😀"),new AgentStreamRequest.HistoryMessage("ASSISTANT","新回答中"));
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void skipsWholeRoundWhenEitherMessageExceeds32KiB(boolean oversizedUser) {
        String large="中".repeat(10923);
        history(List.of(round(3,oversizedUser?large:"question",oversizedUser?"answer":large),round(2,"u","a")));
        assertThat(factory.create(identity,scope).request().history()).extracting(AgentStreamRequest.HistoryMessage::content).containsExactly("u","a");
    }

    @Test void acceptsExactItemAndTotalUtf8Budgets() {
        String chinese="中".repeat(10922)+"aa", emoji="😀".repeat(8192);
        history(List.of(round(3,chinese,emoji),round(2,chinese,emoji)));
        assertThat(factory.create(identity,scope).request().history()).extracting(AgentStreamRequest.HistoryMessage::content)
                .containsExactly(chinese,emoji,chinese,emoji);
    }

    @Test void stopsAtFirstWholeRoundThatCannotFitRatherThanFillingFromOlderRounds() {
        String full="a".repeat(32768);
        history(List.of(round(5,full,full),round(4,full,"b".repeat(32765)),round(3,"ab","cd"),round(2,"a","b")));
        assertThat(factory.create(identity,scope).request().history()).extracting(AgentStreamRequest.HistoryMessage::content)
                .containsExactly(full,"b".repeat(32765),full,full);
    }

    @Test void neverKeepsMoreThanTenRecentRounds() {
        var rounds=new ArrayList<ChatMessageMapper.HistoryRound>();
        for(int i=12;i>0;i--)rounds.add(round(i,"u"+i,"a"+i));
        history(rounds);
        var result=factory.create(identity,scope).request().history();
        assertThat(result).hasSize(20);
        assertThat(result).extracting(AgentStreamRequest.HistoryMessage::content).containsExactlyElementsOf(
                IntStream.rangeClosed(3,12).boxed().flatMap(i->List.of("u"+i,"a"+i).stream()).toList());
    }

    @Test void missingExecutionAndDatabaseFaultsAreSanitized() {
        when(executions.findOwned(1L,101L,701L,801L)).thenReturn(null);
        expect(()->factory.create(identity,scope),ErrorCode.RESOURCE_NOT_FOUND);
        when(executions.findOwned(1L,101L,701L,801L)).thenThrow(new DataAccessResourceFailureException("secret-question"));
        assertThatThrownBy(()->factory.create(identity,scope)).isInstanceOfSatisfying(BusinessException.class,
                e->assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DATA_SERVICE_UNAVAILABLE)).hasMessageNotContaining("secret-question").hasNoCause();
    }

    void history(List<ChatMessageMapper.HistoryRound> rounds) {
        when(messages.findHistoryRounds(1L,101L,701L,801L,1000L,32768,10)).thenReturn(rounds);
    }
    static ChatMessageMapper.HistoryRound round(long n,String question,String answer) {
        return new ChatMessageMapper.HistoryRound(100L+n,n*2-1,n*2,question,answer);
    }
    static ChatMessage user(Long merchant,Long conversation,Long execution,Long seq,String role,String text,String status) {
        return new ChatMessage(1L,merchant,conversation,execution,seq,role,text,status,null,null,null);
    }
    static void expect(Runnable action,ErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(code));
    }
}
