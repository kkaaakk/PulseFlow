package com.pulseflow.campaign.attribution;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pulseflow.entity.AttributionRecord;
import com.pulseflow.entity.AttributionTask;
import com.pulseflow.entity.ClickEvent;
import com.pulseflow.entity.DeliveryTask;
import com.pulseflow.mapper.AttributionRecordMapper;
import com.pulseflow.mapper.AttributionTaskMapper;
import com.pulseflow.mapper.ClickEventMapper;
import com.pulseflow.mapper.DeliveryTaskMapper;
import com.pulseflow.mapper.UserEventMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link AttributionService} — MySQL-only last-touch attribution.
 *
 * <p>Covers successful and expired matching, idempotent duplicate inserts, terminal and
 * not-due short circuits, the MySQL due scan and retry-budget accounting. No Redis and
 * no Docker are involved.</p>
 */
class AttributionServiceTest {

    /**
     * MyBatis-Plus {@code LambdaUpdateWrapper.set()} resolves the entity's column
     * cache eagerly. Without a Spring context the lambda cache is never populated, so we
     * initialize the {@link TableInfoHelper} for {@link AttributionTask} manually.
     */
    @BeforeAll
    static void initMybatisPlusTableInfo() {
        MapperBuilderAssistant assistant =
                new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, AttributionTask.class);
    }

    private AttributionTaskMapper attributionTaskMapper;
    private AttributionRecordMapper attributionRecordMapper;
    private ClickEventMapper clickEventMapper;
    private DeliveryTaskMapper deliveryTaskMapper;
    private UserEventMapper userEventMapper;
    private AttributionService attributionService;

    /**
     * 装配归因 Mapper 与服务替身，重置每个用例的数据和交互记录。
     */
    @BeforeEach
    void setUp() {
        attributionTaskMapper = mock(AttributionTaskMapper.class);
        attributionRecordMapper = mock(AttributionRecordMapper.class);
        clickEventMapper = mock(ClickEventMapper.class);
        deliveryTaskMapper = mock(DeliveryTaskMapper.class);
        userEventMapper = mock(UserEventMapper.class);
        attributionService = new AttributionService(attributionTaskMapper, attributionRecordMapper,
                clickEventMapper, deliveryTaskMapper, userEventMapper);

        // A successful status transition affects exactly one PENDING row.
        when(attributionTaskMapper.update(any(), any())).thenReturn(1);
    }

    private AttributionTask pendingTask() {
        return AttributionTask.builder()
                .id(1L)
                .targetEventId("target-evt-1")
                .userId(1001L)
                .targetEventType("ORDER_PAID")
                .targetEventTime(LocalDateTime.of(2026, 8, 6, 12, 0, 0))
                .status("PENDING")
                .graceUntil(LocalDateTime.of(2026, 8, 6, 12, 5, 0))
                .nextRetryAt(LocalDateTime.of(2026, 8, 6, 12, 5, 0))
                .retryCount(0)
                .build();
    }

    private ClickEvent clickAt(LocalDateTime time, Long taskId) {
        return ClickEvent.builder()
                .id(10L)
                .userId(1001L)
                .taskId(taskId)
                .clickTime(time)
                .clickSource("IN_APP")
                .build();
    }

    private DeliveryTask delivery(LocalDateTime sentAt, Long taskId) {
        return DeliveryTask.builder()
                .id(taskId)
                .userId(1001L)
                .campaignId(300L)
                .channel("IN_APP")
                .status("SENT")
                .sentAt(sentAt)
                .build();
    }

    /**
     * 归因只要求最后一次有效点击与任务归属，不再要求发送状态或 sent_at 已可见。
     */
    @Test
    @DisplayName("click in the 24h window → MATCHED without send-state preconditions")
    void lastTouchAttributionMatchesClick() {
        AttributionTask task = pendingTask();
        when(attributionTaskMapper.selectTargetForUpdate(any())).thenReturn(task);
        when(clickEventMapper.selectLastValid(any(), any(), any()))
                .thenReturn(clickAt(LocalDateTime.of(2026, 8, 6, 10, 0, 0), 500L));
        when(deliveryTaskMapper.selectById(any())).thenReturn(delivery(null, 500L));
        when(attributionRecordMapper.insert(any())).thenReturn(1);

        assertThat(attributionService.executeAttribution("target-evt-1"))
                .isEqualTo(AttributionService.ExecutionResult.MATCHED);

        var record = ArgumentCaptor.forClass(AttributionRecord.class);
        verify(attributionRecordMapper).insert(record.capture());
        assertThat(record.getValue().getUserId()).isEqualTo(1001L);
        assertThat(record.getValue().getCampaignId()).isEqualTo(300L);
        assertThat(record.getValue().getTaskId()).isEqualTo(500L);
        verify(attributionTaskMapper).update(eq(null), any());
    }

    @Test
    @DisplayName("no clicks in the 24h window → EXPIRED")
    void noClickInWindowExpiresTask() {
        when(attributionTaskMapper.selectTargetForUpdate(any())).thenReturn(pendingTask());
        when(clickEventMapper.selectLastValid(any(), any(), any())).thenReturn(null);

        assertThat(attributionService.executeAttribution("target-evt-1"))
                .isEqualTo(AttributionService.ExecutionResult.EXPIRED);

        verify(attributionRecordMapper, never()).insert(any());
        verify(attributionTaskMapper).update(eq(null), any());
    }

    /**
     * 点击指向的任务无法解析到同一用户时，不能把别人的活动写进本次归因。
     */
    @Test
    @DisplayName("a click task that no longer belongs to the user expires the task")
    void foreignOrDeletedTaskExpiresTask() {
        when(attributionTaskMapper.selectTargetForUpdate(any())).thenReturn(pendingTask());
        when(clickEventMapper.selectLastValid(any(), any(), any()))
                .thenReturn(clickAt(LocalDateTime.of(2026, 8, 6, 10, 0, 0), 500L));
        DeliveryTask foreign = delivery(null, 500L);
        foreign.setUserId(9999L);
        when(deliveryTaskMapper.selectById(any())).thenReturn(foreign);

        assertThat(attributionService.executeAttribution("target-evt-1"))
                .isEqualTo(AttributionService.ExecutionResult.EXPIRED);
        verify(attributionRecordMapper, never()).insert(any());
    }

    @Test
    @DisplayName("duplicate attribution insert is idempotent and closes the task")
    void duplicateAttributionIsIdempotent() {
        when(attributionTaskMapper.selectTargetForUpdate(any())).thenReturn(pendingTask());
        when(clickEventMapper.selectLastValid(any(), any(), any()))
                .thenReturn(clickAt(LocalDateTime.of(2026, 8, 6, 10, 0, 0), 500L));
        when(deliveryTaskMapper.selectById(any())).thenReturn(delivery(null, 500L));
        doThrow(new DuplicateKeyException("Duplicate target_event_id"))
                .when(attributionRecordMapper).insert(any());

        assertThatCode(() -> attributionService.executeAttribution("target-evt-1"))
                .doesNotThrowAnyException();

        verify(attributionRecordMapper).insert(any(AttributionRecord.class));
        verify(attributionTaskMapper).update(eq(null), any());
    }

    @Test
    @DisplayName("transient storage failure can be retried and then completes")
    void transientFailureCanBeRetried() {
        when(attributionTaskMapper.selectTargetForUpdate(any())).thenReturn(pendingTask());
        when(clickEventMapper.selectLastValid(any(), any(), any()))
                .thenThrow(new RuntimeException("temporary click store failure"))
                .thenReturn(clickAt(LocalDateTime.of(2026, 8, 6, 10, 0, 0), 500L));
        when(deliveryTaskMapper.selectById(any())).thenReturn(delivery(null, 500L));
        when(attributionRecordMapper.insert(any())).thenReturn(1);

        assertThatThrownBy(() -> attributionService.executeAttribution("target-evt-1"))
                .isInstanceOf(RuntimeException.class);
        assertThat(attributionService.executeAttribution("target-evt-1"))
                .isEqualTo(AttributionService.ExecutionResult.MATCHED);

        verify(attributionRecordMapper).insert(any(AttributionRecord.class));
    }

    @Test
    @DisplayName("terminal task is an idempotent execution success")
    void terminalTaskIsIdempotentSuccess() {
        for (String terminal : List.of("MATCHED", "EXPIRED", "FAILED")) {
            AttributionTask task = pendingTask();
            task.setStatus(terminal);
            when(attributionTaskMapper.selectTargetForUpdate("target-evt-1")).thenReturn(task);

            assertThat(attributionService.executeAttribution("target-evt-1"))
                    .isEqualTo(AttributionService.ExecutionResult.ALREADY_TERMINAL);
        }
        verifyNoInteractions(clickEventMapper, attributionRecordMapper, deliveryTaskMapper);
    }

    @Test
    @DisplayName("a task deleted after the scan is skipped without side effects")
    void missingTaskIsSkipped() {
        when(attributionTaskMapper.selectTargetForUpdate(any())).thenReturn(null);

        assertThat(attributionService.executeAttribution("target-evt-1"))
                .isEqualTo(AttributionService.ExecutionResult.ALREADY_TERMINAL);
        verifyNoInteractions(clickEventMapper, attributionRecordMapper, deliveryTaskMapper);
    }

    @Test
    @DisplayName("a row whose backoff has not elapsed is deferred without writing")
    void notDueTaskIsDeferred() {
        AttributionTask task = pendingTask();
        task.setNextRetryAt(LocalDateTime.now().plusMinutes(5));
        when(attributionTaskMapper.selectTargetForUpdate(any())).thenReturn(task);

        assertThat(attributionService.executeAttribution("target-evt-1"))
                .isEqualTo(AttributionService.ExecutionResult.NOT_DUE);
        verify(attributionTaskMapper, never()).update(any(), any());
        verifyNoInteractions(clickEventMapper, attributionRecordMapper);
    }

    @Test
    @DisplayName("due scan delegates to the indexed MySQL query with an application clock")
    void dueScanUsesMysqlQuery() {
        when(attributionTaskMapper.selectDueTargetEventIds(any(), eq(100))).thenReturn(List.of("a", "b"));
        assertThat(attributionService.findDueTargetEventIds(100)).containsExactly("a", "b");
        verify(attributionTaskMapper).selectDueTargetEventIds(any(), eq(100));
    }

    /**
     * 支付事件在同一事务写入 PENDING 任务，宽限期直接作为首次执行时间。
     */
    @Test
    @DisplayName("target event persists a PENDING task due at the grace deadline")
    void targetEventCreatesDueTask() {
        LocalDateTime targetTime = LocalDateTime.of(2026, 8, 6, 12, 0, 0);
        attributionService.onTargetEvent("target-evt-1", 1001L, "ORDER_PAID", targetTime);

        var task = ArgumentCaptor.forClass(AttributionTask.class);
        verify(attributionTaskMapper).insert(task.capture());
        assertThat(task.getValue().getStatus()).isEqualTo("PENDING");
        assertThat(task.getValue().getGraceUntil()).isEqualTo(targetTime.plusMinutes(5));
        assertThat(task.getValue().getNextRetryAt()).isEqualTo(targetTime.plusMinutes(5));
    }

    @Test
    @DisplayName("a replayed target event never rewrites the existing schedule")
    void duplicateTargetEventIsIgnored() {
        doThrow(new DuplicateKeyException("Duplicate target_event_id"))
                .when(attributionTaskMapper).insert(any());

        attributionService.onTargetEvent("target-evt-1", 1001L, "ORDER_PAID",
                LocalDateTime.of(2026, 8, 6, 12, 0, 0));

        verify(attributionTaskMapper, never()).update(any(), any());
        verify(attributionTaskMapper, never()).selectTargetForUpdate(any());
    }

    /**
     * 退避依次为 30、60、120、240 秒；第 5 次失败直接进入 FAILED，不存在 480 秒退避。
     */
    @Test
    @DisplayName("failure backoff is 30/60/120/240 and the fifth failure ends terminal")
    void failureBackoffAndTerminalBudget() {
        when(attributionTaskMapper.recordFailure(anyString(), anyString(), anyInt(), any(), anyString()))
                .thenReturn(1);

        int[] expectedDelays = {30, 60, 120, 240};
        for (int retryCount = 0; retryCount < expectedDelays.length; retryCount++) {
            String eventId = "retry-" + retryCount;
            when(attributionTaskMapper.selectTargetForUpdate(eventId))
                    .thenReturn(pendingTaskRetry(eventId, retryCount));
            LocalDateTime before = LocalDateTime.now();
            attributionService.recordFailure(eventId, retryCount, new IllegalStateException("boom"));

            var captured = ArgumentCaptor.forClass(LocalDateTime.class);
            verify(attributionTaskMapper).recordFailure(eq(eventId), eq("PENDING"), eq(retryCount + 1),
                    captured.capture(), eq("IllegalStateException"));
            assertThat(captured.getValue())
                    .isBetween(before.plusSeconds(expectedDelays[retryCount] - 1),
                            before.plusSeconds(expectedDelays[retryCount] + 2));
        }

        when(attributionTaskMapper.selectTargetForUpdate("last"))
                .thenReturn(pendingTaskRetry("last", 4));
        attributionService.recordFailure("last", 4, new IllegalStateException("boom"));
        verify(attributionTaskMapper).recordFailure(eq("last"), eq("FAILED"), eq(5),
                isNull(), eq("IllegalStateException"));
    }

    /**
     * 另一个实例已安排退避时，迟到的重复失败不能再次推进重试次数或缩短退避。
     */
    @Test
    @DisplayName("a duplicate failure already scheduled for retry is ignored")
    void duplicateFailureDoesNotAdvanceTheSchedule() {
        AttributionTask task = pendingTaskRetry("dup", 1);
        task.setNextRetryAt(LocalDateTime.now().plusSeconds(20));
        when(attributionTaskMapper.selectTargetForUpdate("dup")).thenReturn(task);

        attributionService.recordFailure("dup", 0, new IllegalStateException("late"));

        verify(attributionTaskMapper, never()).recordFailure(anyString(), anyString(), anyInt(), any(), anyString());
    }

    /**
     * 退避已到期但任务已进入下一轮时，旧轮次的失败仍必须被丢弃。
     */
    @Test
    @DisplayName("a failure from an older execution round cannot consume the new round")
    void staleRoundFailureIsIgnored() {
        AttributionTask task = pendingTaskRetry("stale", 2);
        task.setNextRetryAt(LocalDateTime.now().minusSeconds(1));
        when(attributionTaskMapper.selectTargetForUpdate("stale")).thenReturn(task);

        attributionService.recordFailure("stale", 0, new IllegalStateException("late"));

        verify(attributionTaskMapper, never()).recordFailure(anyString(), anyString(), anyInt(), any(), anyString());
    }

    @Test
    @DisplayName("a terminal task is never given another retry")
    void terminalTaskIsNeverRetried() {
        AttributionTask task = pendingTask();
        task.setStatus("MATCHED");
        when(attributionTaskMapper.selectTargetForUpdate("done")).thenReturn(task);

        attributionService.recordFailure("done", 0, new IllegalStateException("late failure"));

        verify(attributionTaskMapper, never()).recordFailure(anyString(), anyString(), anyInt(), any(), anyString());
    }

    /**
     * 执行失败携带加锁时观察到的轮次，供 recordFailure 完成迟到判定。
     */
    @Test
    @DisplayName("execution failure carries the observed retry round")
    void executionFailureCarriesObservedRound() {
        when(attributionTaskMapper.selectTargetForUpdate("round"))
                .thenReturn(pendingTaskRetry("round", 3));
        when(clickEventMapper.selectLastValid(any(), any(), any()))
                .thenThrow(new IllegalStateException("temporary click store failure"));

        assertThatThrownBy(() -> attributionService.executeAttribution("round"))
                .isInstanceOfSatisfying(AttributionService.AttributionExecutionFailure.class,
                        failure -> assertThat(failure.getObservedRetryCount()).isEqualTo(3))
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    private AttributionTask pendingTaskRetry(String eventId, int retryCount) {
        AttributionTask task = pendingTask();
        task.setTargetEventId(eventId);
        task.setRetryCount(retryCount);
        return task;
    }
}
