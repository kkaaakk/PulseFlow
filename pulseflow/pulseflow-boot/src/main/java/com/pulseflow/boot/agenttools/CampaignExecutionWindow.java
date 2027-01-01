package com.pulseflow.boot.agenttools;

import com.pulseflow.entity.Campaign;

import java.time.LocalDateTime;
import java.time.ZoneId;

/** Read-only projection for an approved schedule with no execution instance. */
enum CampaignExecutionWindow {
    BEFORE_START, IN_WINDOW, ELAPSED;

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    static CampaignExecutionWindow of(Campaign campaign, String executionStatus) {
        return at(campaign, executionStatus, LocalDateTime.now(SHANGHAI));
    }

    static CampaignExecutionWindow at(Campaign campaign, String executionStatus, LocalDateTime now) {
        var start = campaign.getStartTime();
        var end = campaign.getEndTime();
        if (executionStatus != null || !"SCHEDULED".equals(campaign.getTriggerType())
                || !"ACTIVE".equals(campaign.getStatus()) || !"APPROVED".equals(campaign.getApprovalStatus())
                || start == null || end == null || end.isBefore(start)) return null;
        // DeliveryEligibility includes both endpoints of the persisted interval.
        if (now.isBefore(start)) return BEFORE_START;
        return now.isAfter(end) ? ELAPSED : IN_WINDOW;
    }
}
