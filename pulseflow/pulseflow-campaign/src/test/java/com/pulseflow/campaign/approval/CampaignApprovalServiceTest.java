package com.pulseflow.campaign.approval;

import com.pulseflow.campaign.draft.CampaignDraftMapper;
import com.pulseflow.campaign.draft.CampaignSession;
import com.pulseflow.campaign.exception.CampaignConflictException;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.entity.Campaign;
import com.pulseflow.mapper.CampaignMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
        when(campaigns.selectForSummaryUpdate(500L)).thenReturn(campaign);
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
            campaign.setReviewReason("核对通过");
            return 1;
        });
        CampaignApprovalService.DecisionResult result = service.decide(500L, 2, true, "核对通过");
        assertThat(result.approvalStatus()).isEqualTo("APPROVED");
        assertThat(result.idempotent()).isFalse();
        assertThat(campaign.getStatus()).isEqualTo("ACTIVE");
        verify(drafts).decide(eq(500L), eq(2), eq(1L), eq(true), eq("核对通过"), any());

        CampaignApprovalService.DecisionResult replay = service.decide(500L, 2, true, "核对通过");
        assertThat(replay.idempotent()).isTrue();
        assertThatThrownBy(() -> service.decide(500L, 2, false, "核对通过"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");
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
            campaign.setReviewReason("人群过窄");
            return 1;
        });
        CampaignApprovalService.DecisionResult result = service.decide(500L, 2, false, " 人群过窄 ");
        assertThat(result.approvalStatus()).isEqualTo("REJECTED");
        assertThat(campaign.getStatus()).isEqualTo("DRAFT");
        assertThat(service.decide(500L, 2, false, "人群过窄").idempotent()).isTrue();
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelledOrSupersededVersionCannotReplayEvenAnExactDecision(boolean approve) {
        when(session.current()).thenReturn(reviewer);
        campaign.setReviewedBy(1L);
        campaign.setReviewReason("原决定");
        campaign.setApprovalStatus(approve ? "APPROVED" : "REJECTED");
        campaign.setApprovedVersion(approve ? 2 : null);
        campaign.setStatus("CANCELLED");
        assertThatThrownBy(() -> service.decide(500L, 2, approve, "原决定"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");
        campaign.setStatus(approve ? "ACTIVE" : "DRAFT");
        when(campaigns.isCurrentConfirmedDraft(campaign)).thenReturn(false);
        assertThatThrownBy(() -> service.decide(500L, 2, approve, "原决定"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");
        verify(drafts, never()).decide(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void oppositeDecisionChangedReasonAndDifferentReviewerConflict() {
        when(session.current()).thenReturn(reviewer);
        campaign.setReviewedBy(1L);
        campaign.setReviewReason("原决定");
        campaign.setApprovalStatus("REJECTED");
        assertThatThrownBy(() -> service.decide(500L, 2, true, "原决定"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");
        assertThatThrownBy(() -> service.decide(500L, 2, false, "修改理由"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");
        when(session.current()).thenReturn(new CampaignSession.User(2L, true));
        assertThatThrownBy(() -> service.decide(500L, 2, false, "原决定"))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("decision_already_recorded");
        verify(drafts, never()).decide(any(), any(), any(), anyBoolean(), any(), any());
    }
}
