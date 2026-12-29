package com.pulseflow.campaign.delivery;

import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.DeliveryTask;
import com.pulseflow.mapper.CampaignExecutionMapper;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.UserEventMapper;
import com.pulseflow.mapper.UserProfileMapper;
import com.pulseflow.profile.service.UserPreferenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Execution-time eligibility: approval bound to revision, final payment/preference checks. */
class DeliveryEligibilityTest {
    private CampaignMapper campaigns;
    private CampaignExecutionMapper executions;
    private UserProfileMapper profiles;
    private UserEventMapper events;
    private UserPreferenceService preferences;
    private DeliveryEligibility eligibility;

    private final LocalDateTime slot = LocalDateTime.now().withNano(0).minusMinutes(1);
    private Campaign scheduled;
    private DeliveryTask task;

    @BeforeEach
    void setUp() {
        campaigns = mock(CampaignMapper.class);
        executions = mock(CampaignExecutionMapper.class);
        profiles = mock(UserProfileMapper.class);
        events = mock(UserEventMapper.class);
        preferences = mock(UserPreferenceService.class);
        eligibility = new DeliveryEligibility(campaigns, executions, profiles, events, preferences);

        scheduled = Campaign.builder().id(500L).name("召回").status("ACTIVE").triggerType("SCHEDULED")
                .channel("IN_APP").approvalStatus("APPROVED").sourceDraftId(88L).businessVersion(2)
                .approvedVersion(2).createdBy(1024L).reviewedBy(1L).reviewedAt(slot.minusHours(1))
                .messageTemplate("澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。")
                .startTime(slot).endTime(slot.plusHours(1)).build();
        task = DeliveryTask.builder().id(7L).campaignId(500L).userId(3001L).channel("IN_APP")
                .messageContent(scheduled.getMessageTemplate()).dedupKey("31:3001").build();
    }

    private void allowApprovedSchedule() {
        when(campaigns.isCurrentConfirmedDraft(any())).thenReturn(true);
        when(executions.ownsScheduledTask(eq(500L), eq(slot), eq(3001L), eq("31:3001"))).thenReturn(true);
    }

    @Test
    void approvedCurrentRevisionPassesAndNoPaymentIsEligible() {
        allowApprovedSchedule();
        when(profiles.isEnabled(3001L)).thenReturn(true);
        when(events.selectPaidUsers(eq(List.of(3001L)), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(List.of());
        when(preferences.canDeliver(3001L, 500L, "IN_APP")).thenReturn(true);

        assertThat(eligibility.authorizedSchedule(scheduled, slot, LocalDateTime.now())).isTrue();
        assertThat(eligibility.rejection(scheduled, task, LocalDateTime.now())).isNull();
    }

    @Test
    void unapprovedWrongVersionCancelledOrSelfReviewedCampaignsCannotSchedule() {
        LocalDateTime now = LocalDateTime.now();
        Campaign pending = copy(scheduled); pending.setApprovalStatus("PENDING");
        assertThat(eligibility.authorizedSchedule(pending, slot, now)).isFalse();

        Campaign oldVersion = copy(scheduled); oldVersion.setApprovedVersion(1);
        assertThat(eligibility.authorizedSchedule(oldVersion, slot, now)).isFalse();

        Campaign cancelled = copy(scheduled); cancelled.setStatus("CANCELLED");
        assertThat(eligibility.authorizedSchedule(cancelled, slot, now)).isFalse();

        Campaign selfReviewed = copy(scheduled); selfReviewed.setReviewedBy(1024L);
        assertThat(eligibility.authorizedSchedule(selfReviewed, slot, now)).isFalse();

        Campaign superseded = copy(scheduled);
        when(campaigns.isCurrentConfirmedDraft(superseded)).thenReturn(false);
        assertThat(eligibility.authorizedSchedule(superseded, slot, now)).isFalse();

        Campaign noWindow = copy(scheduled); noWindow.setEndTime(null);
        assertThat(eligibility.authorizedSchedule(noWindow, slot, now)).isFalse();

        Campaign push = copy(scheduled); push.setChannel("PUSH");
        assertThat(eligibility.authorizedSchedule(push, slot, now)).isFalse();

        assertThat(eligibility.authorizedSchedule(scheduled, slot.plusMinutes(1), now)).isFalse();
    }

    @Test
    void legacyEventAndDelayedRulesRemainButCannotBeUsedToBypassApproval() {
        LocalDateTime now = LocalDateTime.now();
        Campaign legacyEvent = Campaign.builder().id(600L).status("ACTIVE").triggerType("EVENT")
                .channel("IN_APP").build();
        DeliveryTask eventTask = DeliveryTask.builder().id(8L).campaignId(600L).userId(3001L)
                .channel("IN_APP").dedupKey("600:3001:evt-1").build();
        assertThat(eligibility.authorizedTask(legacyEvent, eventTask, now)).isTrue();

        // A scheduled-style key ("executionId:userId") is never accepted for EVENT/DELAYED.
        DeliveryTask scheduledKey = eventTask; scheduledKey.setDedupKey("31:3001");
        assertThat(eligibility.authorizedTask(legacyEvent, scheduledKey, now)).isFalse();

        // A managed campaign switched to EVENT keeps approval fields and stays rejected.
        Campaign managedAsEvent = Campaign.builder().id(700L).status("ACTIVE").triggerType("EVENT")
                .channel("IN_APP").approvalStatus("APPROVED").sourceDraftId(88L).build();
        DeliveryTask managedTask = DeliveryTask.builder().id(9L).campaignId(700L).userId(3001L)
                .channel("IN_APP").dedupKey("700:3001:evt-1").build();
        assertThat(eligibility.authorizedTask(managedAsEvent, managedTask, now)).isFalse();
    }

    @Test
    void scheduledTaskMustOwnExecutionMatchContentAndBelongToChannel() {
        LocalDateTime now = LocalDateTime.now();
        assertThat(eligibility.authorizedTask(scheduled, task, now)).isFalse(); // no stub => no owner

        allowApprovedSchedule();
        assertThat(eligibility.authorizedTask(scheduled, task, now)).isTrue();

        DeliveryTask changedContent = DeliveryTask.builder().id(7L).campaignId(500L).userId(3001L)
                .channel("IN_APP").messageContent("另一个文案").dedupKey("31:3001").build();
        assertThat(eligibility.authorizedTask(scheduled, changedContent, now)).isFalse();

        DeliveryTask wrongChannel = DeliveryTask.builder().id(7L).campaignId(500L).userId(3001L)
                .channel("PUSH").messageContent(scheduled.getMessageTemplate()).dedupKey("31:3001").build();
        assertThat(eligibility.authorizedTask(scheduled, wrongChannel, now)).isFalse();

        DeliveryTask withEventId = DeliveryTask.builder().id(7L).campaignId(500L).userId(3001L)
                .channel("IN_APP").messageContent(scheduled.getMessageTemplate()).dedupKey("31:3001")
                .triggerEventId("evt-1").build();
        assertThat(eligibility.authorizedTask(scheduled, withEventId, now)).isFalse();
    }

    @Test
    void finalRejectionCoversRevocationDisabledPaymentAndOptOut() {
        LocalDateTime now = LocalDateTime.now();
        assertThat(eligibility.rejection(null, task, now)).isEqualTo("CAMPAIGN_NOT_AUTHORIZED");

        Campaign cancelled = copy(scheduled); cancelled.setStatus("CANCELLED");
        assertThat(eligibility.rejection(cancelled, task, now)).isEqualTo("CAMPAIGN_NOT_AUTHORIZED");

        allowApprovedSchedule();
        when(profiles.isEnabled(3001L)).thenReturn(false);
        assertThat(eligibility.rejection(scheduled, task, now)).isEqualTo("USER_DISABLED");

        when(profiles.isEnabled(3001L)).thenReturn(true);
        when(events.selectPaidUsers(eq(List.of(3001L)), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(List.of(3001L));
        assertThat(eligibility.rejection(scheduled, task, now)).isEqualTo("RECENT_PAYMENT");

        when(events.selectPaidUsers(any(), any(), any())).thenReturn(List.of());
        when(preferences.canDeliver(3001L, 500L, "IN_APP")).thenReturn(false);
        assertThat(eligibility.rejection(scheduled, task, now)).isEqualTo("USER_OPTED_OUT_OR_CONVERTED");
    }

    @Test
    void infrastructureFailurePropagatesInsteadOfAllowingTheSend() {
        allowApprovedSchedule();
        when(profiles.isEnabled(3001L)).thenReturn(true);
        when(events.selectPaidUsers(any(), any(), any())).thenThrow(new IllegalStateException("db unavailable"));
        assertThatThrownBy(() -> eligibility.rejection(scheduled, task, LocalDateTime.now()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("db unavailable");
        verify(preferences, never()).canDeliver(anyLong(), anyLong(), any());
    }

    private Campaign copy(Campaign source) {
        return Campaign.builder().id(source.getId()).name(source.getName()).status(source.getStatus())
                .triggerType(source.getTriggerType()).channel(source.getChannel())
                .approvalStatus(source.getApprovalStatus()).sourceDraftId(source.getSourceDraftId())
                .businessVersion(source.getBusinessVersion()).approvedVersion(source.getApprovedVersion())
                .createdBy(source.getCreatedBy()).reviewedBy(source.getReviewedBy())
                .reviewedAt(source.getReviewedAt()).messageTemplate(source.getMessageTemplate())
                .startTime(source.getStartTime()).endTime(source.getEndTime()).build();
    }
}
