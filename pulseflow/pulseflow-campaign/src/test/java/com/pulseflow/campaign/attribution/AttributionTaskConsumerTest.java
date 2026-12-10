package com.pulseflow.campaign.attribution;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class AttributionTaskConsumerTest {

    private AttributionService attributionService;
    private AttributionTaskConsumer consumer;

    /**
     * 初始化归因消费者及其服务替身。
     */
    @BeforeEach
    void setUp() {
        attributionService = mock(AttributionService.class);
        consumer = new AttributionTaskConsumer(attributionService);
    }

    /**
     * 到期任务按顺序执行，成功路径不额外写入失败状态。
     */
    @Test
    @DisplayName("due tasks are executed and successful ones skip failure recording")
    void executesDueTasks() {
        when(attributionService.findDueTargetEventIds(100)).thenReturn(List.of("target-evt-1"));

        consumer.processDueTasks();

        verify(attributionService).findDueTargetEventIds(100);
        verify(attributionService).executeAttribution("target-evt-1");
        verify(attributionService, never()).recordFailure(anyString(), any(), any());
    }

    /**
     * 执行异常记录一次失败并继续处理后续任务，单条任务不阻塞整批扫描。
     */
    @Test
    @DisplayName("one failed task records failure without blocking the rest of the batch")
    void failureIsRecordedAndBatchContinues() {
        when(attributionService.findDueTargetEventIds(100)).thenReturn(List.of("bad", "good"));
        doThrow(new IllegalStateException("temporary"))
                .when(attributionService).executeAttribution("bad");

        consumer.processDueTasks();

        verify(attributionService).executeAttribution("bad");
        verify(attributionService).recordFailure(eq("bad"), isNull(), any(IllegalStateException.class));
        verify(attributionService).executeAttribution("good");
    }

    /**
     * 执行失败携带的轮次必须原样传给失败记录，用于拒绝迟到的旧轮次失败。
     */
    @Test
    @DisplayName("observed retry round is forwarded to failure recording")
    void observedRoundIsForwarded() {
        when(attributionService.findDueTargetEventIds(100)).thenReturn(List.of("bad"));
        doThrow(new AttributionService.AttributionExecutionFailure("bad", 3,
                new IllegalStateException("temporary")))
                .when(attributionService).executeAttribution("bad");

        consumer.processDueTasks();

        verify(attributionService).recordFailure(eq("bad"), eq(3),
                any(AttributionService.AttributionExecutionFailure.class));
    }

    /**
     * 扫描本身失败时保留下一轮调度，不抛异常终止定时任务。
     */
    @Test
    @DisplayName("a failed due scan keeps the next scheduled pass available")
    void scanFailureDoesNotKillTheSchedule() {
        when(attributionService.findDueTargetEventIds(100)).thenThrow(new IllegalStateException("db down"));

        consumer.processDueTasks();

        verify(attributionService, never()).executeAttribution(anyString());
    }
}
