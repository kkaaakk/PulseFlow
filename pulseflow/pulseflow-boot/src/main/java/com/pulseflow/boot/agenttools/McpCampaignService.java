package com.pulseflow.boot.agenttools;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pulseflow.boot.web.CampaignAccess;
import com.pulseflow.campaign.draft.CampaignDraft;
import com.pulseflow.campaign.draft.CampaignDraftMapper;
import com.pulseflow.campaign.draft.CampaignDraftService;
import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import com.pulseflow.common.util.JsonUtil;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignExecution;
import com.pulseflow.mapper.CampaignExecutionMapper;
import com.pulseflow.mapper.CampaignMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** External projection and draft-only policy. Approval and execution stay on their existing paths. */
@Service
@RequiredArgsConstructor
public class McpCampaignService {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Pattern UUID = Pattern.compile("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern LABEL = Pattern.compile("[\\p{IsHan}a-zA-Z0-9 ·_()（）【】\\-]{1,128}");
    private final CampaignDraftService drafts;
    private final CampaignDraftMapper draftMapper;
    private final CampaignMapper campaigns;
    private final CampaignExecutionMapper executions;
    private final CampaignAccess access;

    public record DraftRequest(String requestId, CampaignDsl dsl, Long draftId, Integer expectedRevision) {}
    public record Receipt(Long draftId, Long rootId, Integer revision, String draftStatus,
                          Long estimatedAudienceCount, OffsetDateTime previewAt, boolean idempotent,
                          Long campaignId) {}
    public enum ObjectType { DRAFT, CAMPAIGN, REQUEST }
    public record Status(Long draftId, Long rootId, Integer revision, boolean latest, Long latestDraftId,
                         String draftStatus, Long campaignId, Long executionId, String name,
                         String campaignStatus, String approvalStatus, String executionStatus,
                         OffsetDateTime scheduledAt, String reviewReason, OffsetDateTime executionDeadline,
                         CampaignExecutionWindow executionWindowState, Integer userDailyLimit,
                         Integer campaignWeeklyLimit) {}

    /** A failed or empty live preview rolls back the insert in the same transaction. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt create(McpClients.Client actor, DraftRequest request) {
        if (!actor.scopes().contains(McpClients.DRAFT) || !Long.valueOf(actor.operatorId()).equals(access.ownerFilter())) {
            throw new CampaignForbiddenException("draft_write_denied");
        }
        String key = key(actor, request.requestId());
        CampaignDsl dsl = request.dsl();
        if ((request.draftId() == null) != (request.expectedRevision() == null)
                || (request.draftId() != null && (request.draftId() <= 0 || request.expectedRevision() <= 0))
                || dsl == null || !validName(dsl.getCampaignName())
                || !"IN_APP".equals(dsl.getChannel()) || dsl.getMessageContent() == null
                || dsl.getMessageContent().length() > 256
                || dsl.getWarnings() != null || dsl.getMissingFields() != null
                || (dsl.getPromotionFacts() != null && !dsl.getPromotionFacts().isEmpty())
                || dsl.getSchedule() == null || !"Asia/Shanghai".equals(dsl.getSchedule().getTimezone())
                || dsl.getSchedule().getSendAt() == null
                || !dsl.getSchedule().getSendAt().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\+08:00")
                || dsl.getFrequencyCap() == null || dsl.getFrequencyCap().getWindowHours() == null
                || !Set.of(24, 168).contains(dsl.getFrequencyCap().getWindowHours())
                || dsl.getAudience() == null || dsl.getAudience().getConditions() == null
                || dsl.getAudience().getConditions().stream().anyMatch(c -> c == null || !(c.getValue() instanceof Integer))) {
            throw new IllegalArgumentException();
        }
        var result = request.draftId() == null
                ? drafts.createDraftResult(key, actor.operatorId(), dsl)
                : drafts.reviseUnconfirmed(request.draftId(), actor.operatorId(), key, dsl, request.expectedRevision());
        CampaignDraft draft = result.draft();
        // Web refresh can clear a previously valid preview. A replay still identifies
        // the committed draft and must not turn into a failed creation.
        if (!result.idempotent()) {
            if (!"VALIDATED".equals(draft.getValidationStatus())
                    || !OffsetDateTime.parse(dsl.getSchedule().getSendAt()).isAfter(OffsetDateTime.now())) {
                throw new IllegalArgumentException();
            }
            if (draft.getEstimatedAudienceCount() == null || draft.getPreviewAt() == null
                    || draft.getProfileDataVersion() == null) {
                throw new AgentGatewayException(422, "preview_unavailable");
            }
            if (draft.getEstimatedAudienceCount() <= 0) throw new AgentGatewayException(422, "preview_empty");
        }
        return new Receipt(draft.getId(), draft.getRootId(), draft.getRevision(), draftStatus(draft),
                draft.getEstimatedAudienceCount(), atShanghai(draft.getPreviewAt()), result.idempotent(),
                draft.getConfirmedCampaignId());
    }

    @Transactional(readOnly = true)
    public Status status(McpClients.Client actor, ObjectType type, String id) {
        if (!actor.scopes().contains(McpClients.CAMPAIGN) || !Long.valueOf(actor.operatorId()).equals(access.ownerFilter())) {
            throw new CampaignForbiddenException("campaign_read_denied");
        }
        Campaign campaign = type == ObjectType.CAMPAIGN ? campaign(number(id)) : null;
        CampaignDraft draft = switch (type) {
            case DRAFT -> draftMapper.selectById(number(id));
            case REQUEST -> draftMapper.byRequest(key(actor, id));
            case CAMPAIGN -> campaign.getSourceDraftId() == null ? null : draftMapper.selectById(campaign.getSourceDraftId());
        };
        CampaignDraft latest = null;
        if (draft != null) {
            access.check(draft.getOperatorId());
            latest = draftMapper.findLatest(draft.getRootId());
            if (latest == null) throw missing();
            access.check(latest.getOperatorId());
            if (campaign == null && draft.getConfirmedCampaignId() != null) {
                campaign = campaign(draft.getConfirmedCampaignId());
            }
            if (campaign != null && (!campaign.getId().equals(draft.getConfirmedCampaignId())
                    || !draft.getId().equals(campaign.getSourceDraftId()))) throw missing();
        } else if (campaign == null || campaign.getSourceDraftId() != null) {
            throw missing();
        }
        boolean current = draft == null || draft.getId().equals(latest.getId());
        Long draftId = draft == null ? null : draft.getId();
        Long rootId = draft == null ? null : draft.getRootId();
        Long latestId = latest == null ? null : latest.getId();
        if (campaign == null) {
            CampaignDsl dsl = JsonUtil.fromJson(draft.getDslJson(), CampaignDsl.class);
            String sendAt = dsl.getSchedule() == null ? null : dsl.getSchedule().getSendAt();
            return new Status(draftId, rootId, draft.getRevision(), current, latestId, draftStatus(draft),
                    null, null, safeName(dsl.getCampaignName()), null, null, null,
                    storedSchedule(sendAt), null, null, null, null, null);
        }
        CampaignExecution execution = executions.selectOne(new LambdaQueryWrapper<CampaignExecution>()
                .eq(CampaignExecution::getCampaignId, campaign.getId()).orderByDesc(CampaignExecution::getId)
                .last("LIMIT 1"));
        String executionStatus = execution == null ? null : execution.getStatus();
        return new Status(draftId, rootId, draft == null ? campaign.getBusinessVersion() : draft.getRevision(),
                current, latestId, draft == null ? null : draftStatus(draft), campaign.getId(),
                execution == null ? null : execution.getId(), safeName(campaign.getName()),
                campaign.getStatus(), campaign.getApprovalStatus(), executionStatus,
                atShanghai(campaign.getStartTime()), "REJECTED".equals(campaign.getApprovalStatus()) ? "REASON_WITHHELD" : null,
                atShanghai(campaign.getEndTime()), CampaignExecutionWindow.of(campaign, executionStatus),
                campaign.getUserDailyLimit(), campaign.getCampaignWeeklyLimit());
    }

    static boolean validUuid(String value) {
        return value != null && UUID.matcher(value).matches();
    }

    private static final Pattern SENSITIVE = Pattern.compile(
            "姓名|住址|地址|收件人|收货人|联系人|手机号|电话|邮箱|身份证|银行卡|用户名|用户编号|用户ID|密码|密钥",
            Pattern.CASE_INSENSITIVE);

    static boolean validName(String name) {
        return name != null && !name.isBlank() && LABEL.matcher(name).matches()
                && !SENSITIVE.matcher(name.replaceAll("[ ·_()（）【】-]", "")).find()
                && name.chars().filter(Character::isDigit).count() < 7;
    }

    static String safeName(String name) {
        return validName(name) ? name : "名称已隐藏";
    }

    private String key(McpClients.Client actor, String requestId) {
        if (!validUuid(requestId)) throw new IllegalArgumentException();
        String uuid = requestId.toLowerCase(Locale.ROOT);
        // V14 had no client id. Only the original operator may recover their previous intent.
        String legacy = "mcp:" + uuid;
        CampaignDraft old = draftMapper.byRequest(legacy);
        if (old != null && Long.valueOf(actor.operatorId()).equals(old.getOperatorId())) return legacy;
        return "mcp:" + actor.id() + ":" + uuid;
    }

    private static Long number(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
        return Long.valueOf(id);
    }

    private Campaign campaign(Long id) {
        Campaign campaign = campaigns.selectById(id);
        if (campaign == null) throw missing();
        access.check(campaign.getCreatedBy());
        return campaign;
    }

    private static String draftStatus(CampaignDraft draft) {
        if (draft.getConfirmedCampaignId() == null && draft.getExpiresAt() != null
                && LocalDateTime.now(SHANGHAI).isAfter(draft.getExpiresAt())) return "EXPIRED";
        return draft.getValidationStatus();
    }

    private static OffsetDateTime atShanghai(LocalDateTime date) {
        return date == null ? null : date.atZone(SHANGHAI).toOffsetDateTime();
    }

    private static OffsetDateTime storedSchedule(String sendAt) {
        if (sendAt == null || sendAt.isBlank()) return null;
        try {
            return OffsetDateTime.parse(sendAt);
        } catch (DateTimeParseException invalid) {
            // Web can save an invalid draft for correction. Its status must remain readable.
            return null;
        }
    }

    private static CampaignResourceNotFoundException missing() {
        return new CampaignResourceNotFoundException("not_found");
    }
}
