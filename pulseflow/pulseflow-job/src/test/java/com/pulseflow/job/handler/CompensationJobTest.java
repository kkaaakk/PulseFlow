package com.pulseflow.job.handler;

import com.pulseflow.campaign.decision.DecisionEngine;
import com.pulseflow.entity.DataCompensationTask;
import com.pulseflow.entity.UserEvent;
import com.pulseflow.event.service.EventPersistenceService;
import com.pulseflow.job.service.CompensationClaimService;
import com.pulseflow.mapper.DataCompensationTaskMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link CompensationJob}: replay contract, backoff and the ownership
 * fence. SQL-side claiming and recovery semantics are covered by the Docker ITs.
 */
class CompensationJobTest {

    private DataCompensationTaskMapper mapper;
    private CompensationClaimService claimService;
    private EventPersistenceService persistence;
    private DecisionEngine decision;
    private CompensationJob job;

    @BeforeEach
    void setUp() {
        mapper = mock(DataCompensationTaskMapper.class);
        claimService = mock(CompensationClaimService.class);
        persistence = mock(EventPersistenceService.class);
        decision = mock(DecisionEngine.class);
        job = new CompensationJob(mapper, claimService, persistence, decision);
        when(mapper.finishAttempt(any(), anyString(), anyInt(), any(), any())).thenReturn(1);
    }

    private DataCompensationTask task(int retryCount) {
        return DataCompensationTask.builder()
                .id(1L)
                .eventId("evt-1")
                .status("PROCESSING")
                .retryCount(retryCount)
                .lockedAt(LocalDateTime.now().withNano(0))
                .build();
    }

    private void canonicalContext(String eventId) {
        when(persistence.loadCanonical(eventId)).thenReturn(
                new EventPersistenceService.PersistResult(
                        UserEvent.builder().eventId(eventId).userId(9L)
                                .eventType("ADD_CART").effectiveEventTime(LocalDateTime.now()).build(),
                        Map.of("eventId", eventId, "eventType", "ADD_CART", "userId", 9L)));
    }

    @Test
    @DisplayName("successful replay evaluates only the decision and marks the task DONE")
    void successfulReplayMarksDone() {
        DataCompensationTask task = task(2);
        when(claimService.claimOne()).thenReturn(task);
        canonicalContext("evt-1");

        job.execute();

        verify(decision).evaluate(Map.of("eventId", "evt-1", "eventType", "ADD_CART", "userId", 9L));
        verify(mapper).finishAttempt(task, "DONE", 2, null, null);
        verify(persistence).loadCanonical("evt-1");
    }

    @Test
    @DisplayName("first replay failure requeues with a 30 second backoff")
    void firstFailureSchedulesBackoff() {
        DataCompensationTask task = task(0);
        when(claimService.claimOne()).thenReturn(task);
        canonicalContext("evt-1");
        doThrow(new IllegalStateException("decision unavailable")).when(decision).evaluate(any());

        LocalDateTime before = LocalDateTime.now();
        job.execute();

        var next = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(mapper).finishAttempt(eq(task), eq("PENDING"), eq(1),
                eq("IllegalStateException"), next.capture());
        assertThat(next.getValue()).isBetween(before.plusSeconds(29), before.plusSeconds(32));
    }

    @Test
    @DisplayName("a failure on the final attempt ends in the FAILED terminal state")
    void finalFailureEndsTerminal() {
        DataCompensationTask task = task(4);
        when(claimService.claimOne()).thenReturn(task);
        canonicalContext("evt-1");
        doThrow(new IllegalStateException("decision unavailable")).when(decision).evaluate(any());

        job.execute();

        verify(mapper).finishAttempt(task, "FAILED", 5, "IllegalStateException", null);
    }

    @Test
    @DisplayName("a missing canonical event becomes a stable failure code")
    void missingCanonicalEventUsesStableCode() {
        DataCompensationTask task = task(0);
        when(claimService.claimOne()).thenReturn(task);
        when(persistence.loadCanonical("evt-1"))
                .thenThrow(new IllegalStateException("CANONICAL_EVENT_MISSING"));

        job.execute();

        verify(decision, never()).evaluate(any());
        verify(mapper).finishAttempt(eq(task), eq("PENDING"), eq(1),
                eq("CANONICAL_EVENT_MISSING"), any());
    }

    @Test
    @DisplayName("a stale executor cannot overwrite the result owned by the new lease")
    void staleExecutorDoesNotOverwrite() {
        DataCompensationTask task = task(0);
        when(claimService.claimOne()).thenReturn(task);
        canonicalContext("evt-1");
        when(mapper.finishAttempt(any(), anyString(), anyInt(), any(), any())).thenReturn(0);

        assertThatCode(() -> job.execute()).doesNotThrowAnyException();
        verify(mapper).finishAttempt(task, "DONE", 0, null, null);
    }

    @Test
    @DisplayName("no due task skips replay entirely")
    void noDueTaskSkipsReplay() {
        when(claimService.claimOne()).thenReturn(null);

        job.execute();

        verifyNoInteractions(persistence, decision);
        verify(mapper, never()).finishAttempt(any(), anyString(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("stale recovery and exhausted rows are closed before claiming")
    void recoveryRunsBeforeClaim() {
        when(claimService.claimOne()).thenReturn(null);

        job.execute();

        verify(mapper).recoverStaleUnderBudget(any(), any(), eq(CompensationClaimService.MAX_RETRY));
        verify(mapper).failStaleExhausted(any(), eq(CompensationClaimService.MAX_RETRY));
        verify(mapper).failExhaustedPending(eq(CompensationClaimService.MAX_RETRY));
    }
}
