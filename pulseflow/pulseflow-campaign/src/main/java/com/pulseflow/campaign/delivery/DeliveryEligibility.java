package com.pulseflow.campaign.delivery;

import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.DeliveryTask;
import com.pulseflow.mapper.CampaignExecutionMapper;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.UserEventMapper;
import com.pulseflow.mapper.UserProfileMapper;
import com.pulseflow.profile.service.UserPreferenceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/** A confirmed revision has exactly one immutable campaign. Its id follows each task through retries. */
@Service
@RequiredArgsConstructor
public class DeliveryEligibility {
    public static final class ScheduleRevokedException extends IllegalStateException {}

    private final CampaignMapper campaigns;
    private final CampaignExecutionMapper executions;
    private final UserProfileMapper profiles;
    private final UserEventMapper events;
    private final UserPreferenceService preferences;

    public boolean authorizedSchedule(Campaign c, LocalDateTime slot, LocalDateTime now) {
        return active(c, now) && "SCHEDULED".equals(c.getTriggerType())
                && "IN_APP".equals(c.getChannel()) && c.getCronExpression() == null
                && slot != null && slot.equals(c.getStartTime()) && c.getEndTime() != null
                && "APPROVED".equals(c.getApprovalStatus()) && c.getSourceDraftId() != null
                && c.getBusinessVersion() != null && c.getBusinessVersion() > 0
                && c.getBusinessVersion().equals(c.getApprovedVersion())
                && c.getCreatedBy() != null && c.getReviewedBy() != null && c.getReviewedAt() != null
                && !c.getCreatedBy().equals(c.getReviewedBy()) && campaigns.isCurrentConfirmedDraft(c);
    }

    private boolean active(Campaign c, LocalDateTime now) {
        return c != null && "ACTIVE".equals(c.getStatus())
                && (c.getStartTime() == null || !now.isBefore(c.getStartTime()))
                && (c.getEndTime() == null || !now.isAfter(c.getEndTime()));
    }

    boolean authorizedTask(Campaign c, DeliveryTask task, LocalDateTime now) {
        if (c == null || task == null || task.getChannel() == null
                || !task.getChannel().equals(c.getChannel()) || !active(c, now)) return false;
        if ("SCHEDULED".equals(c.getTriggerType())) {
            return authorizedSchedule(c, c.getStartTime(), now)
                    && task.getTriggerEventId() == null
                    && Objects.equals(task.getMessageContent(), c.getMessageTemplate())
                    && executions.ownsScheduledTask(c.getId(), c.getStartTime(), task.getUserId(), task.getDedupKey());
        }
        // EVENT/DELAYED have no approval requirements. A managed campaign or an old
        // execution:user key must never become exempt merely by changing trigger_type.
        return ("EVENT".equals(c.getTriggerType()) || "DELAYED".equals(c.getTriggerType()))
                && c.getSourceDraftId() == null && c.getApprovalStatus() == null
                && c.getApprovedVersion() == null && c.getBusinessVersion() == null
                && task.getDedupKey() != null && !task.getDedupKey().matches("[0-9]+:[0-9]+");
    }

    /** Null means eligible. Infrastructure errors escape to the existing retry path, never to allow. */
    public String rejection(Campaign c, DeliveryTask task, LocalDateTime now) {
        if (!authorizedTask(c, task, now)) return "CAMPAIGN_NOT_AUTHORIZED";
        Long user = task.getUserId();
        if ("SCHEDULED".equals(c.getTriggerType())) {
            // Managed schedules are recall campaigns. Use current payment facts in
            // case the user's payment arrived after selection and task creation.
            if (!profiles.isEnabled(user)) return "USER_DISABLED";
            BehaviorWindow window = new BehaviorWindow(now.toLocalDate());
            if (!events.selectPaidUsers(List.of(user), window.purchaseStart(), window.endExclusive()).isEmpty()) {
                return "RECENT_PAYMENT";
            }
        }
        return preferences.canDeliver(user, c.getId(), c.getChannel()) ? null : "USER_OPTED_OUT_OR_CONVERTED";
    }
}
