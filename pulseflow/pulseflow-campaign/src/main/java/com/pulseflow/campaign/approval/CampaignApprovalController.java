package com.pulseflow.campaign.approval;

import com.pulseflow.campaign.exception.CampaignConflictException;
import com.pulseflow.common.model.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** Reviewer-only decision endpoint; never exposed through agent tool or MCP routes. */
@RestController
@RequestMapping("/api/campaigns")
@RequiredArgsConstructor
public class CampaignApprovalController {
    private final CampaignApprovalService approvals;

    public record DecisionRequest(Integer revision, Boolean approve, String reason) {}
    public record DecisionResponse(Long campaignId, String approvalStatus, Integer businessVersion,
                                   boolean idempotent) {}

    /**
     * 记录当前待审版本的单级人工审批决定。批准与激活在同一事务内完成。
     */
    @PostMapping("/{id}/decision")
    public ApiResponse<DecisionResponse> decide(@PathVariable Long id, @RequestBody DecisionRequest request) {
        if (request == null || request.approve() == null) {
            throw new CampaignConflictException("invalid_decision_request");
        }
        CampaignApprovalService.DecisionResult result =
                approvals.decide(id, request.revision(), request.approve(), request.reason());
        return ApiResponse.success(new DecisionResponse(result.campaignId(), result.approvalStatus(),
                result.businessVersion(), result.idempotent()));
    }
}
