package com.pulseflow.common.enums;

public enum AttributionTaskStatus {
    PENDING,
    MATCHED,
    EXPIRED,
    /** Retry budget exhausted; terminal so one task cannot block the scan forever. */
    FAILED
}
