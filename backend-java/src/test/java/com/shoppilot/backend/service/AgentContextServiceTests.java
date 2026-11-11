package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentContextServiceTests {
    private static final Instant NOW=Instant.parse("2026-11-11T02:00:00.123Z");
    private static final String REQUEST="abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private final ExecutionGrantService grants=mock(ExecutionGrantService.class);
    private final ConversationMapper conversations=mock(ConversationMapper.class);
    private final ChatMessageMapper messages=mock(ChatMessageMapper.class);
    private final AgentContextService service=new AgentContextService(grants,conversations,messages,Clock.fixed(NOW,ZoneOffset.UTC));
    private Conversation conversation;

    @BeforeEach void setup() {
        when(grants.verifyContext("opaque",801L,701L,REQUEST)).thenReturn(context(NOW.plusSeconds(180),NOW.plusSeconds(210)));
        conversation=new Conversation();conversation.setId(701L);conversation.setMerchantId(1L);conversation.setUserId(101L);
        when(conversations.findOwnedById(1L,101L,701L)).thenReturn(conversation);
        when(messages.findRole(1L,701L,801L,"USER")).thenReturn(message(1L,701L,801L,"USER"));
    }
    @Test void readsOnlyThePersistedUserForThisExecution() {
        var result=service.context("opaque",801L,701L,REQUEST);
        assertThat(result.question()).isEqualTo("当前执行的问题😀");assertThat(result.merchantId()).isEqualTo("1");
        assertThat(result.userId()).isEqualTo("101");assertThat(result.requestId()).isEqualTo(REQUEST);
        assertThat(result.serverTime()).isEqualTo("2026-11-11T02:00:00.123Z");
        assertThat(result.timePolicy()).isNull();assertThat(result.statisticsPolicy()).isNull();
        verify(messages).findRole(1L,701L,801L,"USER");verifyNoMoreInteractions(messages);
    }
    @ParameterizedTest @ValueSource(strings={"execution","conversation","merchant","role","missing"})
    void refusesAnUnrelatedMessageEvenIfMapperReturnsIt(String failure) {
        when(messages.findRole(1L,701L,801L,"USER")).thenReturn(failure.equals("missing")?null:
                message(failure.equals("merchant")?2L:1L,failure.equals("conversation")?702L:701L,
                        failure.equals("execution")?802L:801L,failure.equals("role")?"ASSISTANT":"USER"));
        expect(ErrorCode.INTERNAL_ERROR);
    }
    @ParameterizedTest @ValueSource(strings={"missing","merchant","user","conversation"})
    void conversationMustBelongToTheRecoveredIdentity(String failure) {
        if(failure.equals("missing"))when(conversations.findOwnedById(1L,101L,701L)).thenReturn(null);
        if(failure.equals("merchant"))conversation.setMerchantId(2L);
        if(failure.equals("user"))conversation.setUserId(102L);
        if(failure.equals("conversation"))conversation.setId(702L);
        expect(ErrorCode.EXECUTION_GRANT_INVALID);verifyNoInteractions(messages);
    }
    @ParameterizedTest @ValueSource(strings={"deadline","grant"})
    void expirationDuringContextReadsStillFailsClosed(String limit) {
        when(grants.verifyContext("opaque",801L,701L,REQUEST)).thenReturn(context(
                limit.equals("deadline")?NOW:NOW.plusSeconds(180),limit.equals("grant")?NOW:NOW.plusSeconds(210)));
        expect(ErrorCode.EXECUTION_GRANT_INVALID);
    }
    @Test void rejectedGrantDoesNotReadAnyMessagesOrConversations() {
        when(grants.verifyContext("opaque",801L,701L,REQUEST)).thenThrow(new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID));
        expect(ErrorCode.EXECUTION_GRANT_INVALID);verifyNoInteractions(conversations,messages);
    }
    @Test void dataFailureDoesNotExposeDatabaseException() {
        when(messages.findRole(1L,701L,801L,"USER")).thenThrow(new DataAccessResourceFailureException("private database detail"));
        expect(ErrorCode.DATA_SERVICE_UNAVAILABLE);
    }
    private void expect(ErrorCode code) {
        assertThatThrownBy(()->service.context("opaque",801L,701L,REQUEST)).isInstanceOfSatisfying(BusinessException.class,
                e->{assertThat(e.getErrorCode()).isEqualTo(code);assertThat(e.getMessage()).doesNotContain("private database detail");});
    }
    private static ExecutionGrantService.VerifiedContext context(Instant deadline,Instant expires) {
        return new ExecutionGrantService.VerifiedContext(1L,101L,801L,701L,REQUEST,deadline,expires,
                ExecutionGrantService.ACTIONS.stream().sorted().toList());
    }
    private static ChatMessage message(Long merchant,Long conversation,Long execution,String role) {
        return new ChatMessage(901L,merchant,conversation,execution,1L,role,"当前执行的问题😀","COMPLETE",null,NOW,NOW);
    }
}
