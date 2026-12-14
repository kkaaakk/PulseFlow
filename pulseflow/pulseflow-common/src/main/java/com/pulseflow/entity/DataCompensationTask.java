package com.pulseflow.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Durable retry obligation for a marketing decision that failed after the event
 * transaction committed. The canonical event itself is never copied here; the
 * replay reads it from {@code user_event} by {@code eventId}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("data_compensation_task")
public class DataCompensationTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String eventId;

    @Builder.Default
    private String status = "PENDING";

    @Builder.Default
    private Integer retryCount = 0;

    private LocalDateTime nextRetryAt;

    private LocalDateTime lockedAt;

    private String lastError;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
