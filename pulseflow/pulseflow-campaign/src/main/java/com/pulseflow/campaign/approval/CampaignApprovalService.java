package com.pulseflow.campaign.approval;

import com.pulseflow.campaign.draft.CampaignDraftMapper;
import com.pulseflow.campaign.draft.CampaignSession;
import com.pulseflow.campaign.exception.CampaignConflictException;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import com.pulseflow.entity.Campaign;
import com.pulseflow.mapper.CampaignMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * Single-level human approval bound to one immutable draft revision. The reviewer identity,
 * role and state are always taken from the server session and database, never request data.
 */
@Service
@RequiredArgsConstructor
public class CampaignApprovalService {
    private final CampaignMapper campaigns;
    private final CampaignDraftMapper drafts;
    private final CampaignSession session;

    public record DecisionResult(Long campaignId, String approvalStatus, Integer businessVersion, boolean idempotent) {}

    /**
     * 批准即激活，驳回不发布。重复相同决定幂等返回，相反决定或过期版本冲突。
     */
    @Transactional
    public DecisionResult decide(Long campaignId, Integer revision, Boolean approve, String reason) {
        CampaignSession.User actor = session.current();
        if (!actor.reviewer()) throw new CampaignForbiddenException("reviewer_required");
        if (campaignId == null || campaignId <= 0 || revision == null || revision < 1 || approve == null) {
            throw new IllegalArgumentException("invalid_decision_request");
        }
        String cleanReason = normalizeReason(reason);
        if (!approve && cleanReason == null) {
            throw new IllegalArgumentException("rejection_reason_required");
        }
        if (cleanReason != null && cleanReason.length() > 256) {
            throw new IllegalArgumentException("reason_too_long");
        }
        Campaign campaign = campaigns.selectForSummaryUpdate(campaignId);
        if (campaign == null || campaign.getSourceDraftId() == null || campaign.getBusinessVersion() == null) {
            throw new CampaignResourceNotFoundException("Campaign not found: " + campaignId);
        }
        if (actor.id().equals(campaign.getCreatedBy())) {
            throw new CampaignForbiddenException("self_review_forbidden");
        }
        if (campaign.getReviewedBy() != null) {
            if (replayable(campaign, actor, revision, approve, cleanReason)) {
                return new DecisionResult(campaignId, campaign.getApprovalStatus(),
                        campaign.getBusinessVersion(), true);
            }
            throw new CampaignConflictException("decision_already_recorded");
        }
        if (!campaign.getBusinessVersion().equals(revision)
                || !"PENDING".equals(campaign.getApprovalStatus())
                || !"DRAFT".equals(campaign.getStatus())
                || !campaigns.isCurrentConfirmedDraft(campaign)) {
            throw new CampaignConflictException("stale_approval_request");
        }
        LocalDateTime now = LocalDateTime.now();
        if (approve && (campaign.getStartTime() == null || !campaign.getStartTime().isAfter(now))) {
            throw new CampaignConflictException("campaign_already_started");
        }
        int updated = drafts.decide(campaignId, revision, actor.id(), approve, cleanReason, now);
        if (updated != 1) {
            throw new CampaignConflictException("stale_approval_request");
        }
        return new DecisionResult(campaignId, approve ? "APPROVED" : "REJECTED", revision, false);
    }

    /**
     * Identical decision replay is idempotent only while its outcome is still effective:
     * an approved campaign must still be ACTIVE (not superseded/cancelled), a rejected one DRAFT.
     */
    private boolean replayable(Campaign campaign, CampaignSession.User actor, Integer revision,
                               boolean approve, String reason) {
        return actor.id().equals(campaign.getReviewedBy())
                && revision.equals(campaign.getBusinessVersion())
                && Objects.equals(reason, normalizeReason(campaign.getReviewReason()))
                && (approve
                    ? "APPROVED".equals(campaign.getApprovalStatus()) && "ACTIVE".equals(campaign.getStatus())
                        && revision.equals(campaign.getApprovedVersion())
                    : "REJECTED".equals(campaign.getApprovalStatus()) && "DRAFT".equals(campaign.getStatus())
                        && campaign.getApprovedVersion() == null)
                && campaigns.isCurrentConfirmedDraft(campaign);
    }

    private static String normalizeReason(String reason) {
        return reason == null || reason.trim().isEmpty() ? null : reason.trim();
    }
}
