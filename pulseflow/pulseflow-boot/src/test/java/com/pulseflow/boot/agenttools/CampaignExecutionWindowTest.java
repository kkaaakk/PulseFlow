package com.pulseflow.boot.agenttools;

import com.pulseflow.entity.Campaign;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static com.pulseflow.boot.agenttools.CampaignExecutionWindow.*;
import static org.assertj.core.api.Assertions.assertThat;

class CampaignExecutionWindowTest {
    private final LocalDateTime start = LocalDateTime.parse("2027-01-01T10:00:00");
    private final LocalDateTime end = start.plusMinutes(37);
    private final Campaign campaign = Campaign.builder().triggerType("SCHEDULED").status("ACTIVE")
            .approvalStatus("APPROVED").startTime(start).endTime(end).build();

    @Test
    void usesPersistedDeadlineAndIncludesBothEndpoints() {
        assertThat(at(campaign, null, start.minusNanos(1))).isEqualTo(BEFORE_START);
        assertThat(at(campaign, null, start)).isEqualTo(IN_WINDOW);
        assertThat(at(campaign, null, end)).isEqualTo(IN_WINDOW);
        assertThat(at(campaign, null, end.plusNanos(1))).isEqualTo(ELAPSED);
        assertThat(campaign.getStatus()).isEqualTo("ACTIVE");
    }

    @Test
    void doesNotInferMissingTimingOrReplaceAnExecutionOrClosedState() {
        assertThat(at(campaign, "PENDING", end.plusMinutes(1))).isNull();
        assertThat(at(campaign, "DONE", end.plusMinutes(1))).isNull();
        campaign.setEndTime(null);
        assertThat(at(campaign, null, end)).isNull();
        campaign.setEndTime(end);
        campaign.setStatus("CLOSED");
        assertThat(at(campaign, null, end)).isNull();
        campaign.setStatus("CANCELLED");
        assertThat(at(campaign, null, end)).isNull();
    }
}
