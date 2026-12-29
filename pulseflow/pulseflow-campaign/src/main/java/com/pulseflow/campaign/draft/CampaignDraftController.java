package com.pulseflow.campaign.draft;

import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import com.pulseflow.common.model.ApiResponse;
import com.pulseflow.common.util.JsonUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

/** Authenticated, versioned lifecycle for operator-owned Campaign drafts. */
@RestController
@RequestMapping("/api/campaign-drafts")
@RequiredArgsConstructor
public class CampaignDraftController {
    private final CampaignDraftService drafts;
    private final CampaignSession session;

    public record CreateRequest(String requestId, CampaignDsl dsl) {}
    public record UpdateRequest(String requestId, CampaignDsl dsl) {}
    public record DraftResponse(Long draftId, Long rootId, Integer revision, String status,
                                CampaignDsl dsl, List<String> errors, List<String> warnings,
                                Long estimatedAudienceCount, String dataVersion, LocalDateTime previewAt,
                                String approvalStatus, Long campaignId, String campaignStatus,
                                String reviewReason, boolean current, boolean own, LocalDateTime expiresAt) {}
    public record ConfirmResponse(Long campaignId, Long draftId, boolean idempotent) {}

    /**
     * 创建草稿；登录身份仅从服务端会话读取。
     */
    @PostMapping
    public ApiResponse<DraftResponse> create(@RequestBody CreateRequest request) {
        CampaignSession.User user = session.current();
        CampaignDraft draft = drafts.createDraft(request.requestId(), session.operatorId(), request.dsl());
        return ApiResponse.success(response(draft, user));
    }

    /**
     * 列出当前用户可见的草稿：运营为本人草稿，审批人为待审及已提交审批的草稿。
     */
    @GetMapping
    public ApiResponse<List<DraftResponse>> list() {
        CampaignSession.User user = session.current();
        List<DraftResponse> items = drafts.visibleDrafts(user.id(), user.reviewer(), null)
                .stream().map(view -> response(view, user)).toList();
        return ApiResponse.success(items);
    }

    /**
     * 按草稿 ID 读取详情，归属由服务层按角色与数据范围校验。
     */
    @GetMapping("/{id}")
    public ApiResponse<DraftResponse> get(@PathVariable Long id) {
        CampaignSession.User user = session.current();
        CampaignDraftMapper.View view = drafts.visibleDrafts(user.id(), user.reviewer(), id)
                .stream().findFirst().orElseThrow(() -> new CampaignResourceNotFoundException("Draft not found"));
        return ApiResponse.success(response(view, user));
    }

    /**
     * 修改草稿业务配置：不原地覆盖，而是生成新的业务版本并使旧版本授权失效。
     */
    @PutMapping("/{id}")
    public ApiResponse<DraftResponse> update(@PathVariable Long id, @RequestBody UpdateRequest request) {
        CampaignSession.User user = session.current();
        CampaignDraft created = drafts.createRevision(id, session.operatorId(), request.requestId(), request.dsl()).draft();
        return ApiResponse.success(response(created, user));
    }

    /**
     * 重新计算最新草稿的人群预估人群规模并保存预估时间。
     */
    @PostMapping("/{id}/refresh-preview")
    public ApiResponse<DraftResponse> refreshPreview(@PathVariable Long id) {
        CampaignSession.User user = session.current();
        CampaignDraft draft = drafts.refreshPreview(id, session.operatorId()).draft();
        return ApiResponse.success(response(draft, user));
    }

    /**
     * 由本人提交当前版本供主管审批；创建 DRAFT 待审批活动，重复提交复用既有活动。
     */
    @PostMapping("/{id}/confirm")
    public ApiResponse<ConfirmResponse> confirm(@PathVariable Long id) {
        CampaignSession.User user = session.current();
        CampaignDraftService.ConfirmResult result = drafts.confirmAndCreate(id, session.operatorId());
        return ApiResponse.success(new ConfirmResponse(result.campaignId(), result.draftId(), result.idempotent()));
    }

    private DraftResponse response(CampaignDraft draft, CampaignSession.User user) {
        boolean latest = true;
        String approvalStatus = null;
        String campaignStatus = null;
        String reviewReason = null;
        if (draft instanceof CampaignDraftMapper.View view) {
            latest = view.isLatest();
            approvalStatus = view.getApprovalStatus();
            campaignStatus = view.getCampaignStatus();
            reviewReason = view.getReviewReason();
        }
        return new DraftResponse(draft.getId(), draft.getRootId(),
                draft.getRevision() == null ? 1 : draft.getRevision(),
                draft.getValidationStatus(), JsonUtil.fromJson(draft.getDslJson(), CampaignDsl.class),
                stringList(draft.getValidationErrorsJson()), stringList(draft.getWarningsJson()),
                draft.getEstimatedAudienceCount(), draft.getProfileDataVersion(), draft.getPreviewAt(),
                approvalStatus, draft.getConfirmedCampaignId(), campaignStatus, reviewReason,
                latest, user.id().equals(draft.getOperatorId()), draft.getExpiresAt());
    }

    @SuppressWarnings("unchecked")
    private List<String> stringList(String json) {
        if (json == null) return List.of();
        try {
            List<String> list = JsonUtil.fromJson(json, List.class);
            return list == null ? List.of() : list;
        } catch (RuntimeException e) {
            return List.of();
        }
    }
}
