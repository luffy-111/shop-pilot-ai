package com.shoppilot.backend.service;

import com.shoppilot.backend.mapper.AgentExecutionMapper;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExecutionRecoveryServiceTests {
    private final java.time.Clock clock=java.time.Clock.fixed(Instant.parse("2026-11-09T02:00:05Z"),java.time.ZoneOffset.UTC);
    private final AgentExecutionMapper mapper=mock(AgentExecutionMapper.class);
    private final AgentExecutionService executions=mock(AgentExecutionService.class);
    @Test void defaultOffNeverChecksSchemaOrScans() {
        assertThat(new ExecutionRecoveryService(mapper,executions,clock,false).recoverExpired()).isZero();verifyNoInteractions(mapper,executions);
    }
    @Test void missingSourceColumnRejectsBeforeScanningOrWriting() {
        assertThatThrownBy(()->new ExecutionRecoveryService(mapper,executions,clock,true).recoverExpired()).isInstanceOf(IllegalStateException.class);
        verify(mapper,never()).expired(anyInt(),any(),any(),any());verifyNoInteractions(executions);
    }
    @Test void globalOptInUsesBoundedKeysetPagesAndIndependentRecoveries() {
        var candidate=new AgentExecutionMapper.Candidate(9L,1L,2L,3L,Instant.parse("2026-11-09T02:00:00Z"));
        when(mapper.sourceColumnPresent()).thenReturn(1);when(mapper.expired(100,null,null,clock.instant())).thenReturn(List.of(candidate));
        when(mapper.expired(100,candidate.deadlineAt(),9L,clock.instant())).thenReturn(List.of());when(executions.recoverOne(candidate)).thenReturn(true);
        assertThat(new ExecutionRecoveryService(mapper,executions,clock,true).recoverExpired()).isEqualTo(1);
        verify(mapper).expired(100,candidate.deadlineAt(),9L,clock.instant());verify(executions).recoverOne(candidate);
    }
    @Test void selectedRecoveryNeverPerformsGlobalCandidateScan() {
        when(mapper.sourceColumnPresent()).thenReturn(1);var candidate=new AgentExecutionMapper.Candidate(9L,1L,2L,3L,Instant.EPOCH);
        new ExecutionRecoveryService(mapper,executions,clock,false).recoverSelected(List.of(candidate));
        verify(mapper,never()).expired(anyInt(),any(),any(),any());verify(executions).recoverOne(candidate);
    }
}
