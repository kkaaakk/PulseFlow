package com.pulseflow.campaign.approval;

import com.pulseflow.campaign.draft.CampaignDraftMapper;
import com.pulseflow.campaign.draft.CampaignSession;
import com.pulseflow.campaign.exception.CampaignConflictException;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.entity.Campaign;
import com.pulseflow.mapper.CampaignMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Human approval bound to a single revision; identity always comes from the server session. */
class CampaignApprovalServiceTest {
    private CampaignMapper campaigns;
    private CampaignDraftMapper drafts;
    private CampaignSession session;
    private CampaignApprovalService service;
    private Campaign campaign;

    private final CampaignSession.User operator = new CampaignSession.User(1024L, false);
    private final CampaignSession.User reviewer = new CampaignSession.User(1L, true);

    @BeforeEach
    void setUp() {
        campaigns = mock(CampaignMapper.class);
        drafts = mock(CampaignDraftMapper.class);
        session = mock(CampaignSession.class);
        service = new CampaignApprovalService(campaigns, drafts, session);
        campaign = Campaign.builder().id(500L).name("召回").status("DRAFT").triggerType("SCHEDULED")
                .channel("IN_APP").approvalStatus("PENDING").businessVersion(2).sourceDraftId(88L)
                .createdBy(1024L).startTime(java.time.LocalDateTime.now().plusHours(1)).build();
        when(campaigns.selectById(500L)).thenReturn(campaign);
        when(campaigns.isCurrentConfirmedDraft(any())).thenReturn(true);
    }

    @Test
    void approveActivatesAndBindsApprovedVersion() {
        when(session.current()).thenReturn(reviewer);
        when(drafts.decide(eq(500L), eq(2), eq(1L), eq(true), eq("核对通过"), any())).thenAnswer(inv -> {
            campaign.setStatus("ACTIVE");
            campaign.setApprovalStatus("APPROVED");
            campaign.setApprovedVersion(2);
            campaign.setReviewedBy(1L);
            return 1;
        });
        CampaignApprovalService.DecisionResult result = service.decide(500L, 2, true, "核对通过");
        assertThat(result.approvalStatus()).isEqualTo("APPROVED");
        assertThat(result.idempotent()).isFalse();
        assertThat(campaign.getStatus()).isEqualTo("ACTIVE");
        verify(drafts).decide(eq(500L), eq(2), eq(1L), eq(true), eq("核对通过"), any());

        CampaignApprovalService.DecisionResult replay = service.decide(500L, 2, true, "核对通过");
        assertThat(replay.idempotent()).isTrue();
        verify(drafts, times(1)).decide(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void operatorCannotApprove() {
        when(session.current()).thenReturn(operator);
        assertThatThrownBy(() -> service.decide(500L, 2, true, "自审"))
                .isInstanceOf(CampaignForbiddenException.class);
        verify(drafts, never()).decide(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void creatorCannotReviewOwnCampaignEvenIfReviewerRole() {
        when(session.current()).thenReturn(new CampaignSession.User(1024L, true));
        assertThatThrownBy(() -> service.decide(500L, 2, true, "自审"))
                .isInstanceOf(CampaignForbiddenException.class).hasMessageContaining("self_review");
    }

    @Test
    void rejectionRequiresReasonAndDoesNotActivate() {
        when(session.current()).thenReturn(reviewer);
        assertThatThrownBy(() -> service.decide(500L, 2, false, "  "))
                .isInstanceOf(IllegalArgumentException.class);
        when(drafts.decide(eq(500L), eq(2), eq(1L), eq(false), eq("人群过窄"), any())).thenAnswer(inv -> {
            campaign.setApprovalStatus("REJECTED");
            campaign.setReviewedBy(1L);
            return 1;
        });
        CampaignApprovalService.DecisionResult result = service.decide(500L, 2, false, " 人群过窄 ");
        assertThat(result.approvalStatus()).isEqualTo("REJECTED");
        assertThat(campaign.getStatus()).isEqualTo("DRAFT");
        verify(drafts).decide(eq(500L), eq(2), eq(1L), eq(false), eq("人群过窄"), any());
    }

    @Test
    void staleVersionOrExpiredDraftIsRejected() {
        when(session.current()).thenReturn(reviewer);
        assertThatThrownBy(() -> service.decide(500L, 1, true, "旧版本"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("stale_approval_request");
        when(campaigns.isCurrentConfirmedDraft(any())).thenReturn(false);
        assertThatThrownBy(() -> service.decide(500L, 2, true, "已替代"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("stale_approval_request");
        verify(drafts, never()).decide(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void supersededApprovedCampaignCannotReplayOldAuthorization() {
        when(session.current()).thenReturn(reviewer);
        campaign.setReviewedBy(1L);
        campaign.setApprovalStatus("APPROVED");
        campaign.setApprovedVersion(2);
        campaign.setStatus("CANCELLED");
        assertThatThrownBy(() -> service.decide(500L, 2, true, "复用旧批准"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");
        verify(drafts, never()).decide(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void oppositeDecisionConflictsAndConcurrentSecondApproverIsRejected() {
        when(session.current()).thenReturn(reviewer);
        campaign.setReviewedBy(1L);
        campaign.setApprovalStatus("REJECTED");
        assertThatThrownBy(() -> service.decide(500L, 2, true, "改判"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");

        Campaign other = Campaign.builder().id(501L).status("DRAFT").approvalStatus("PENDING")
                .businessVersion(1).sourceDraftId(89L).createdBy(1024L).startTime(java.time.LocalDateTime.now().plusHours(1)).build();
        when(campaigns.selectById(501L)).thenReturn(other);
        when(session.current()).thenReturn(new CampaignSession.User(2L, true));
        when(drafts.decide(eq(501L), eq(1), eq(2L), eq(true), any(), any())).thenReturn(0);
        other.setReviewedBy(1L);
        other.setApprovalStatus("APPROVED");
        assertThatThrownBy(() -> service.decide(501L, 1, true, "并发"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");
    }
}
