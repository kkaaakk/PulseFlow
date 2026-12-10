package com.pulseflow.common.enums;

/**
 * Marketing-decision compensation lifecycle. There is exactly one business
 * (replaying a failed marketing decision), so no task-type dimension exists.
 */
public enum CompensationStatus {
    PENDING,
    PROCESSING,
    DONE,
    FAILED
}
