package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.CreateConversationRequest;
import com.shoppilot.backend.dto.ConversationListQuery;
import com.shoppilot.backend.dto.MessageListQuery;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.vo.SourceView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.*;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConversationServiceTests {
    private final ConversationMapper mapper = mock(ConversationMapper.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final TransactionStatus transaction = mock(TransactionStatus.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final ConversationService service = new ConversationService(mapper, manager, json);

    @BeforeEach
    void initialize() {
        when(manager.getTransaction(any())).thenAnswer(call -> {
            TransactionDefinition definition = call.getArgument(0);
            assertThat(definition.isReadOnly()).isFalse();
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getTimeout()).isEqualTo(5);
            return transaction;
        });
        doAnswer(call -> { ((Conversation) call.getArgument(0)).setId(701L); return 1; }).when(mapper).insert(any());
        when(mapper.findOwnedById(1L, 101L, 701L)).thenReturn(stored());
    }

    static Stream<String> validTitles() {
        return Stream.of(null, "a", "中".repeat(200), "😀".repeat(200), " \u3000本周分析\u3000\n",
                " ".repeat(201) + "a".repeat(200) + " ", "内部\n换行", "\u00a0标题\u00a0");
    }

    @ParameterizedTest
    @MethodSource("validTitles")
    void requestNormalizesOnlyStripAndCountsUnicodeCodePoints(String title) {
        String expected = title == null ? null : title.strip();
        assertThat(new CreateConversationRequest(title).normalizedTitle()).isEqualTo(expected);
        verifyNoInteractions(mapper, manager);
    }

    static Stream<String> invalidTitles() {
        return Stream.of("", " \n\t\u3000", "a".repeat(201), "中".repeat(201), "😀".repeat(201));
    }

    @ParameterizedTest
    @MethodSource("invalidTitles")
    void requestRejectsBlankAndMoreThanTwoHundredCodePointsBeforeTransaction(String title) {
        expect(() -> service.create(1L, 101L, new CreateConversationRequest(title)), ErrorCode.PARAM_INVALID);
        verifyNoInteractions(mapper, manager);
    }

    @Test
    void generatedIdAndDatabaseTimesAreReadWithinOneTransactionBeforeCommit() {
        var result = service.create(1L, 101L, new CreateConversationRequest("  标题  "));
        var order = inOrder(manager, mapper);
        order.verify(manager).getTransaction(any());
        order.verify(mapper).insert(argThat(row -> row.getMerchantId().equals(1L) && row.getUserId().equals(101L)
                && row.getTitle().equals("标题") && row.getCreatedAt() == null && row.getNextMessageSeq() == null));
        order.verify(mapper).findOwnedById(1L, 101L, 701L);
        order.verify(manager).commit(transaction);
        assertThat(result.id()).isEqualTo("701");
        assertThat(result.title()).isEqualTo("数据库回读标题");
        assertThat(result.createdAt()).isEqualTo("2026-11-09T02:00:00.123Z");
        assertThat(result.updatedAt()).isEqualTo(result.createdAt());
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void absentTitleIsBoundAsNullRatherThanAnInventedDefault() {
        service.create(1L, 101L, new CreateConversationRequest(null));
        verify(mapper).insert(argThat(row -> row.getTitle() == null));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void invalidAffectedRowCountRollsBackWithoutReading(int count) {
        doReturn(count).when(mapper).insert(any());
        expect(() -> service.create(1L, 101L, new CreateConversationRequest(null)), ErrorCode.INTERNAL_ERROR);
        verify(mapper, never()).findOwnedById(any(), any(), any());
        verify(manager).rollback(transaction);
    }

    @Test
    void missingGeneratedKeyAndMissingOwnedReadAreInternalFailures() {
        doReturn(1).when(mapper).insert(any());
        expect(() -> service.create(1L, 101L, new CreateConversationRequest(null)), ErrorCode.INTERNAL_ERROR);
        doAnswer(call -> { ((Conversation) call.getArgument(0)).setId(701L); return 1; }).when(mapper).insert(any());
        doReturn(null).when(mapper).findOwnedById(1L, 101L, 701L);
        expect(() -> service.create(1L, 101L, new CreateConversationRequest(null)), ErrorCode.INTERNAL_ERROR);
        verify(manager, times(2)).rollback(transaction);
    }

    @Test
    void insertAndReadFailuresRollbackAndTimeoutsRemain503() {
        for (RuntimeException fault : List.of(new QueryTimeoutException("超时"), new DataAccessResourceFailureException("故障"))) {
            doThrow(fault).when(mapper).insert(any());
            expect(() -> service.create(1L, 101L, new CreateConversationRequest(null)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
        doAnswer(call -> { ((Conversation) call.getArgument(0)).setId(701L); return 1; }).when(mapper).insert(any());
        doThrow(new QueryTimeoutException("回读超时")).when(mapper).findOwnedById(1L, 101L, 701L);
        expect(() -> service.create(1L, 101L, new CreateConversationRequest(null)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager, times(3)).rollback(transaction);
    }

    @Test
    void commitFailureDoesNotReturnSuccessOrRetryTheInsert() {
        doThrow(new TransactionSystemException("提交失败")).when(manager).commit(transaction);
        expect(() -> service.create(1L, 101L, new CreateConversationRequest(null)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(mapper).insert(any());
        verify(manager).commit(transaction);
    }

    @Test
    void connectionTransactionTimeoutAndUnexpectedErrorsKeepTheirMeanings() {
        doThrow(new CannotCreateTransactionException("连接不可用")).when(manager).getTransaction(any());
        expect(() -> service.create(1L, 101L, new CreateConversationRequest(null)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        doThrow(new TransactionTimedOutException("事务超时")).when(manager).getTransaction(any());
        expect(() -> service.create(1L, 101L, new CreateConversationRequest(null)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        doReturn(transaction).when(manager).getTransaction(any());
        doThrow(new IllegalStateException("程序错误")).when(mapper).insert(any());
        assertThatThrownBy(() -> service.create(1L, 101L, new CreateConversationRequest(null))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void listUsesIndependentReadOnlyRepeatableReadAndBothOwnerIds() {
        prepareRead();
        var row = stored();
        row.setId(9007199254740993L);
        row.setTitle(null);
        when(mapper.countByOwner(1L, 101L)).thenReturn(Long.MAX_VALUE);
        when(mapper.findPageByOwner(1L, 101L, 50, 50L)).thenReturn(List.of(row));
        var result = service.list(1L, 101L, new ConversationListQuery(2, 50));
        assertThat(result.total()).isEqualTo("9223372036854775807");
        assertThat(result.page()).isEqualTo(2);
        assertThat(result.pageSize()).isEqualTo(50);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).id()).isEqualTo("9007199254740993");
        assertThat(result.items().get(0).title()).isNull();
        assertThat(result.items().get(0).updatedAt()).isEqualTo("2026-11-09T02:00:00.123Z");
        var order = inOrder(manager, mapper);
        order.verify(manager).getTransaction(any());
        order.verify(mapper).countByOwner(1L, 101L);
        order.verify(mapper).findPageByOwner(1L, 101L, 50, 50L);
        order.verify(manager).commit(transaction);
        verifyNoMoreInteractions(mapper);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 3})
    void emptyAndBeyondLastPageStillRunBothQueriesAndKeepRequestedPage(long total) {
        prepareRead();
        when(mapper.countByOwner(1L, 101L)).thenReturn(total);
        when(mapper.findPageByOwner(1L, 101L, 100, 999900L)).thenReturn(List.of());
        var result = service.list(1L, 101L, new ConversationListQuery(10000, 100));
        assertThat(result.items()).isEmpty();
        assertThat(result.total()).isEqualTo(Long.toString(total));
        assertThat(result.page()).isEqualTo(10000);
        verify(mapper).countByOwner(1L, 101L);
        verify(mapper).findPageByOwner(1L, 101L, 100, 999900L);
        verifyNoMoreInteractions(mapper);
    }

    @ParameterizedTest
    @ValueSource(strings = {"count", "page"})
    void listQueryTimeoutAndDependencyFailureRollbackWithoutPartialSuccess(String phase) {
        prepareRead();
        if (phase.equals("count")) doThrow(new QueryTimeoutException("统计超时")).when(mapper).countByOwner(1L, 101L);
        else doThrow(new DataAccessResourceFailureException("分页故障")).when(mapper).findPageByOwner(1L, 101L, 20, 0L);
        expect(() -> service.list(1L, 101L, new ConversationListQuery(1, 20)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager).rollback(transaction);
        verify(manager, never()).commit(any());
        if (phase.equals("count")) verify(mapper, never()).findPageByOwner(any(), any(), anyInt(), anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void listTransactionStartFailureOrTimeoutDoesNotQuery(boolean timeout) {
        RuntimeException failure = timeout ? new TransactionTimedOutException("事务超时") : new CannotCreateTransactionException("连接故障");
        doThrow(failure).when(manager).getTransaction(any());
        expect(() -> service.list(1L, 101L, new ConversationListQuery(1, 20)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verifyNoInteractions(mapper);
    }

    @Test
    void listCommitFailureIs503AndUnknownQueryBugIsNotHiddenAsDependencyFailure() {
        prepareRead();
        doThrow(new TransactionSystemException("只读事务提交失败")).when(manager).commit(transaction);
        expect(() -> service.list(1L, 101L, new ConversationListQuery(1, 20)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        doThrow(new IllegalStateException("程序错误")).when(mapper).countByOwner(1L, 101L);
        assertThatThrownBy(() -> service.list(1L, 101L, new ConversationListQuery(1, 20))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void listVisitorUsesReadOnlyRepeatableReadAndNeverFallsBackWhenEmpty() {
        var empty = service.listVisitor(1L, 101L, new ConversationListQuery(1, 20), java.util.Set.of());
        assertThat(empty.items()).isEmpty();
        assertThat(empty.total()).isEqualTo("0");
        verifyNoInteractions(manager, mapper);

        prepareRead();
        var ids = java.util.Set.of(701L, 702L);
        when(mapper.findVisitorPage(1L, 101L, ids, 20, 0L)).thenReturn(List.of(stored()));
        var result = service.listVisitor(1L, 101L, new ConversationListQuery(1, 20), ids);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).id()).isEqualTo("701");
        assertThat(result.total()).isEqualTo("2");
        var order = inOrder(manager, mapper);
        order.verify(manager).getTransaction(any());
        order.verify(mapper).findVisitorPage(1L, 101L, ids, 20, 0L);
        order.verify(manager).commit(transaction);
        verify(mapper, never()).findPageByOwner(any(), any(), anyInt(), anyLong());
        verify(mapper, never()).countByOwner(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"begin", "timeout", "queryTimeout", "resource", "commit"})
    void listVisitorMapsOnlyInfrastructureFailuresTo503AndRollsBack(String stage) {
        var ids = java.util.Set.of(701L);
        prepareRead();
        if (stage.equals("begin")) doThrow(new CannotCreateTransactionException("连接故障")).when(manager).getTransaction(any());
        if (stage.equals("timeout")) doThrow(new TransactionTimedOutException("事务超时")).when(manager).getTransaction(any());
        if (stage.equals("queryTimeout")) doThrow(new QueryTimeoutException("查询超时")).when(mapper).findVisitorPage(1L, 101L, ids, 20, 0L);
        if (stage.equals("resource")) doThrow(new DataAccessResourceFailureException("数据库不可用")).when(mapper).findVisitorPage(1L, 101L, ids, 20, 0L);
        if (stage.equals("commit")) doThrow(new TransactionSystemException("只读事务提交失败")).when(manager).commit(transaction);

        expect(() -> service.listVisitor(1L, 101L, new ConversationListQuery(1, 20), ids), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        if (stage.equals("begin") || stage.equals("timeout")) verifyNoInteractions(mapper);
        if (stage.equals("queryTimeout") || stage.equals("resource")) {
            verify(manager).rollback(transaction);
            verify(manager, never()).commit(any());
        }
    }

    @Test
    void listVisitorDoesNotMaskBusinessOrProgrammingErrorsAs503() {
        prepareRead();
        var ids = java.util.Set.of(701L);
        doThrow(new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED)).when(mapper).findVisitorPage(1L, 101L, ids, 20, 0L);
        expect(() -> service.listVisitor(1L, 101L, new ConversationListQuery(1, 20), ids), ErrorCode.EXECUTION_SCOPE_DENIED);

        doThrow(new IllegalStateException("编程错误")).when(mapper).findVisitorPage(1L, 101L, ids, 20, 0L);
        assertThatThrownBy(() -> service.listVisitor(1L, 101L, new ConversationListQuery(1, 20), ids))
                .isInstanceOf(IllegalStateException.class);
    }

    private void prepareRead() {
        doAnswer(call -> {
            TransactionDefinition definition = call.getArgument(0);
            assertThat(definition.isReadOnly()).isTrue();
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getTimeout()).isEqualTo(5);
            return transaction;
        }).when(manager).getTransaction(any());
        when(mapper.findPageByOwner(any(), any(), anyInt(), anyLong())).thenReturn(List.of());
    }

    @Test
    void messageHistoryTakesLatestPlusOneThenReturnsAscendingWithExclusiveCursor() {
        prepareRead();
        var rows = new ArrayList<ChatMessage>();
        for (long seq = 65; seq >= 45; seq--) rows.add(message(seq, null));
        when(mapper.findMessagesByOwner(1L, 101L, 701L, null, 21)).thenReturn(rows);
        var result = service.messages(1L, 101L, 701L, new MessageListQuery(20, null));
        assertThat(result.items()).hasSize(20);
        assertThat(result.items().stream().map(row -> Long.valueOf(row.seqNo())).toList())
                .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(46, 65).boxed().toList());
        assertThat(result.hasMore()).isTrue();
        assertThat(result.nextBeforeSeqNo()).isEqualTo("46");
        assertThat(result.items().get(0).content()).isEqualTo("  原文😀\n\"46\"  ");
        assertThat(result.items().get(0).createdAt()).isEqualTo("2026-11-09T02:00:00.123Z");
        var order = inOrder(manager, mapper);
        order.verify(manager).getTransaction(any());
        order.verify(mapper).findOwnedById(1L, 101L, 701L);
        order.verify(mapper).findMessagesByOwner(1L, 101L, 701L, null, 21);
        order.verify(manager).commit(transaction);
        verifyNoMoreInteractions(mapper);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 20})
    void emptyAndExactSizeMessagePagesHaveNoMoreAndNullCursor(int size) {
        prepareRead();
        var rows = new ArrayList<ChatMessage>();
        for (long seq = size; seq > 0; seq--) rows.add(message(seq, null));
        when(mapper.findMessagesByOwner(1L, 101L, 701L, 46L, 21)).thenReturn(rows);
        var result = service.messages(1L, 101L, 701L, new MessageListQuery(20, 46L));
        assertThat(result.items()).hasSize(size);
        assertThat(result.hasMore()).isFalse();
        assertThat(result.nextBeforeSeqNo()).isNull();
        verify(mapper).findOwnedById(1L, 101L, 701L);
        verify(mapper).findMessagesByOwner(1L, 101L, 701L, 46L, 21);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void invisibleConversationStopsAfterOwnerLookup() {
        prepareRead();
        expect(() -> service.messages(2L, 202L, 701L, new MessageListQuery(20, null)), ErrorCode.RESOURCE_NOT_FOUND);
        verify(mapper).findOwnedById(2L, 202L, 701L);
        verifyNoMoreInteractions(mapper);
        verify(manager).rollback(transaction);
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner", "messages", "begin", "commit"})
    void messageReadDependencyFailuresNeverBecomeEmptySuccessOr504(String stage) {
        prepareRead();
        if (stage.equals("owner")) doThrow(new QueryTimeoutException("归属查询超时")).when(mapper).findOwnedById(1L, 101L, 701L);
        if (stage.equals("messages")) doThrow(new DataAccessResourceFailureException("消息查询故障")).when(mapper).findMessagesByOwner(1L, 101L, 701L, null, 21);
        if (stage.equals("begin")) doThrow(new CannotCreateTransactionException("连接故障")).when(manager).getTransaction(any());
        if (stage.equals("commit")) doThrow(new TransactionSystemException("只读提交失败")).when(manager).commit(transaction);
        expect(() -> service.messages(1L, 101L, 701L, new MessageListQuery(20, null)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        if (stage.equals("begin")) verifyNoInteractions(mapper);
        if (stage.equals("owner")) verify(mapper, never()).findMessagesByOwner(any(), any(), any(), any(), anyInt());
    }

    @Test
    void malformedStoredSourceIsInternalDataFailureAndDoesNotExposeTheJson() {
        prepareRead();
        when(mapper.findMessagesByOwner(1L, 101L, 701L, null, 21)).thenReturn(List.of(message(1L, "[{}]")));
        expect(() -> service.messages(1L, 101L, 701L, new MessageListQuery(20, null)), ErrorCode.INTERNAL_ERROR);
        verify(manager).rollback(transaction);
    }

    @Test
    void sourceSnapshotKeepsNullEmptyArrayOriginalTextAndOnlyFivePublicFields() {
        assertThat(SourceView.readSnapshot(null, json)).isNull();
        assertThat(SourceView.readSnapshot("[]", json)).isEmpty();
        String stored = """
                [{"document_id":"9223372036854775807","chunk_id":" 原始片段 ","original_filename":" 历史😀.md ",
                  "storage_key":"private/test","internal_key":"test-only","page":2147483647,"heading":""},
                 {"document_id":"1","chunk_id":"x","original_filename":"y"}]
                """;
        var result = SourceView.readSnapshot(stored, json);
        assertThat(result.get(0).chunkId()).isEqualTo(" 原始片段 ");
        assertThat(result.get(0).originalFilename()).isEqualTo(" 历史😀.md ");
        assertThat(result.get(0).page()).isEqualTo(Integer.MAX_VALUE);
        assertThat(result.get(0).heading()).isEmpty();
        var serialized = json.readTree(json.writeValueAsString(result));
        assertThat(serialized.get(0).propertyNames()).containsExactlyInAnyOrder("document_id", "chunk_id", "original_filename", "page", "heading");
        assertThat(serialized.get(1).get("page").isNull()).isTrue();
        assertThat(serialized.get(1).get("heading").isNull()).isTrue();
        assertThat(json.writeValueAsString(result)).doesNotContain("storage_key", "internal_key", "private/test");
    }

    static Stream<String> invalidSourceSnapshots() {
        var bad = new ArrayList<String>(List.of("", " ", "null", "{}", "[", "[] []", "[null]", "[1]", "[\"x\"]", "[{}]"));
        for (String id : List.of("null", "1", "\"0\"", "\"01\"", "\"+1\"", "\"9223372036854775808\"")) {
            bad.add("[{\"document_id\":" + id + ",\"chunk_id\":\"x\",\"original_filename\":\"y\"}]");
        }
        for (String name : List.of("chunk_id", "original_filename")) {
            for (String value : List.of("null", "1", "\"\"", "true", "[]", "{}")) {
                String other = name.equals("chunk_id") ? "original_filename" : "chunk_id";
                bad.add("[{\"document_id\":\"1\",\"" + name + "\":" + value + ",\"" + other + "\":\"x\"}]");
            }
            bad.add("[{\"document_id\":\"1\",\"" + (name.equals("chunk_id") ? "original_filename" : "chunk_id") + "\":\"x\"}]");
        }
        for (String value : List.of("0", "-1", "1.0", "2147483648", "\"1\"", "true", "[]", "{}")) {
            bad.add("[{\"document_id\":\"1\",\"chunk_id\":\"x\",\"original_filename\":\"y\",\"page\":" + value + "}]");
        }
        bad.add("[{\"document_id\":\"1\",\"chunk_id\":\"x\",\"original_filename\":\"y\",\"heading\":1}]");
        bad.add("[{\"chunk_id\":\"x\",\"original_filename\":\"y\"}]");
        return bad.stream();
    }

    @ParameterizedTest
    @MethodSource("invalidSourceSnapshots")
    void sourceStructureErrorsAreAlwaysInternalWithoutOriginalData(String stored) {
        assertThatThrownBy(() -> SourceView.readSnapshot(stored, json)).isInstanceOfSatisfying(BusinessException.class, error -> {
            assertThat(error.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);
            assertThat(error.getData()).isNull();
            assertThat(error.getMessage()).isEqualTo(ErrorCode.INTERNAL_ERROR.getMessage());
            assertThat(error.getCause()).isNull();
        });
        verifyNoInteractions(mapper, manager);
    }

    private ChatMessage message(long seq, String sources) {
        return new ChatMessage(9007199254740993L + seq, 1L, 701L, 800L, seq, "ASSISTANT", "  原文😀\n\"" + seq + "\"  ",
                "PARTIAL", sources, Instant.parse("2026-11-09T02:00:00.123Z"), Instant.parse("2026-11-09T02:00:00.123Z"));
    }

    private Conversation stored() {
        var row = new Conversation();
        row.setId(701L);
        row.setMerchantId(1L);
        row.setUserId(101L);
        row.setTitle("数据库回读标题");
        row.setNextMessageSeq(1L);
        row.setCreatedAt(Instant.parse("2026-11-09T02:00:00.123Z"));
        row.setUpdatedAt(row.getCreatedAt());
        return row;
    }

    private void expect(Runnable action, ErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }
}
