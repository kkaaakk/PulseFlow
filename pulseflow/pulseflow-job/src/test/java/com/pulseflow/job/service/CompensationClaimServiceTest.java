package com.pulseflow.job.service;

import com.pulseflow.entity.DataCompensationTask;
import com.pulseflow.mapper.DataCompensationTaskMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CompensationClaimServiceTest {

    private DataCompensationTaskMapper mapper;
    private CompensationClaimService service;

    @BeforeEach
    void setUp() {
        mapper = mock(DataCompensationTaskMapper.class);
        service = new CompensationClaimService(mapper);
    }

    @Test
    @DisplayName("a due task is moved to PROCESSING with the same lease the finish fence uses")
    void claimMarksProcessing() {
        DataCompensationTask task = DataCompensationTask.builder()
                .id(7L).eventId("evt-7").status("PENDING").retryCount(2).build();
        when(mapper.selectOneDueForUpdate(any(), eq(CompensationClaimService.MAX_RETRY))).thenReturn(task);
        when(mapper.markProcessing(eq(7L), any())).thenReturn(1);

        DataCompensationTask claimed = service.claimOne();

        assertThat(claimed.getStatus()).isEqualTo("PROCESSING");
        assertThat(claimed.getLockedAt()).isNotNull();
        assertThat(claimed.getLockedAt().getNano()).isZero();
        verify(mapper).markProcessing(7L, claimed.getLockedAt());
    }

    @Test
    @DisplayName("no due task returns null without writing")
    void noDueTaskReturnsNull() {
        when(mapper.selectOneDueForUpdate(any(), eq(CompensationClaimService.MAX_RETRY))).thenReturn(null);

        assertThat(service.claimOne()).isNull();
        verify(mapper, never()).markProcessing(any(), any());
    }

    @Test
    @DisplayName("a lost claim throws instead of replaying an unowned row")
    void lostClaimThrows() {
        DataCompensationTask task = DataCompensationTask.builder()
                .id(7L).eventId("evt-7").status("PENDING").retryCount(0).build();
        when(mapper.selectOneDueForUpdate(any(), eq(CompensationClaimService.MAX_RETRY))).thenReturn(task);
        when(mapper.markProcessing(eq(7L), any(LocalDateTime.class))).thenReturn(0);

        assertThatThrownBy(() -> service.claimOne())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("did not update");
    }
}
