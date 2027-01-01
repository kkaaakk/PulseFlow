package com.pulseflow.boot.agenttools;

import com.pulseflow.boot.agenttools.AgentToolDtos.AudienceRequest;
import com.pulseflow.boot.agenttools.AgentToolDtos.AudienceResponse;
import com.pulseflow.boot.agenttools.AgentToolDtos.LookupCandidate;
import com.pulseflow.boot.agenttools.AgentToolDtos.LookupResponse;
import com.pulseflow.boot.agenttools.AgentToolDtos.Metadata;
import com.pulseflow.boot.agenttools.AgentToolDtos.PerformanceResponse;
import com.pulseflow.boot.agenttools.AgentToolDtos.Validation;
import com.pulseflow.boot.web.CampaignAccess;
import com.pulseflow.campaign.analytics.CampaignPerformanceSummary;
import com.pulseflow.campaign.analytics.PerformanceSummaryCalculator;
import com.pulseflow.campaign.draft.CampaignDraft;
import com.pulseflow.campaign.draft.CampaignDraftMapper;
import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.dsl.DslValidationResult;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import com.pulseflow.campaign.preview.AudiencePreviewResult;
import com.pulseflow.campaign.preview.AudiencePreviewService;
import com.pulseflow.campaign.validation.CampaignDslValidator;
import com.pulseflow.common.util.JsonUtil;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignExecution;
import com.pulseflow.entity.DeliveryTask;
import com.pulseflow.mapper.AttributionRecordMapper;
import com.pulseflow.mapper.CampaignExecutionMapper;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.DeliveryTaskMapper;
import io.opentelemetry.instrumentation.annotations.WithSpan;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Read-only adapters over existing Java business services and summaries. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AgentToolService {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private final CampaignMapper campaigns;
    private final PerformanceSummaryCalculator calculator;
    private final CampaignDslValidator validator;
    private final AudiencePreviewService previewService;
    private final CampaignDraftMapper drafts;
    private final AttributionRecordMapper attributions;
    private final DeliveryTaskMapper tasks;
    private final CampaignExecutionMapper executions;
    private final JdbcTemplate jdbc;
    private final CampaignAccess access;

    /**
     * 按共享计算器读取当前事实；保持只读 Tool 权限，不落库、不返回陈旧快照。
     * 返回来源草稿的初始预估、审批状态、最近执行状态和归因记录数，并明确标记为暂定数据。
     */
    @WithSpan("agent-tools.performance")
    public PerformanceResponse performance(Long campaignId) {
        if (campaignId == null || campaignId <= 0) throw new IllegalArgumentException("invalid_campaign_id");
        Campaign campaign = campaigns.selectById(campaignId);
        if (campaign == null) throw new CampaignResourceNotFoundException("Campaign not found");
        access.check(campaign.getCreatedBy());
        CampaignPerformanceSummary summary = calculator.readCurrent(campaignId);
        Instant calculatedAt = toInstant(summary.getCalculatedAt());
        Metadata meta = new Metadata(UUID.randomUUID().toString(), Instant.now(),
                calculatedAt == null ? null : "campaign-summary:" + calculatedAt,
                "campaign-summary", List.of());
        CampaignDraft source = campaign.getSourceDraftId() == null ? null
                : drafts.selectById(campaign.getSourceDraftId());
        if (source != null) access.check(source.getOperatorId());
        String executionStatus = latestExecutionStatus(campaignId);
        long taskCount = tasks.selectCount(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<DeliveryTask>()
                .eq(DeliveryTask::getCampaignId, campaignId));
        return new PerformanceResponse(meta, campaignId, true,
                summary.getTargetAudienceCount(), summary.getSentCount(),
                summary.getDeliveredCount(), summary.getClickedCount(),
                summary.getConvertedCount(), summary.getDeliveryRate(), summary.getClickRate(),
                summary.getConversionRate(), calculatedAt,
                source == null ? null : source.getEstimatedAudienceCount(),
                source == null ? null : toInstant(source.getPreviewAt()),
                executionStatus, campaign.getApprovalStatus(),
                attributions.countValidAttributions(campaignId), taskCount,
                campaign.getStatus(), "PROVISIONAL");
    }

    /**
     * 在调用者授权范围内按活动编号、草稿编号、精确名称或最近活动定位业务对象，最多返回五个候选。
     * 绝不接受模型提供的主体标识，也不返回用户明细。
     */
    @WithSpan("agent-tools.campaign-lookup")
    public LookupResponse lookup(Long campaignId, Long draftId, String name, boolean recent) {
        return lookup(campaignId, draftId, name, recent, false);
    }

    @WithSpan("mcp.campaign-lookup")
    public LookupResponse externalLookup(Long campaignId, Long draftId, String name, boolean recent) {
        try {
            return lookup(campaignId, draftId, name, recent, true);
        } catch (CampaignResourceNotFoundException missing) {
            return new LookupResponse(AgentMetricService.metadata("campaign-lookup", List.of()), List.of());
        }
    }

    private LookupResponse lookup(Long campaignId, Long draftId, String name, boolean recent,
                                  boolean excludeCancelledNames) {
        int selectors = (campaignId != null ? 1 : 0) + (draftId != null ? 1 : 0)
                + (name != null ? 1 : 0) + (recent ? 1 : 0);
        if (selectors != 1) throw new IllegalArgumentException("invalid_lookup_selector");
        Long owner = access.ownerFilter();
        List<LookupCandidate> candidates = new ArrayList<>();
        if (draftId != null) {
            if (draftId <= 0) throw new IllegalArgumentException("invalid_lookup_selector");
            CampaignDraft draft = drafts.selectById(draftId);
            if (draft == null) throw new CampaignResourceNotFoundException("Draft not found");
            Campaign campaign = draft.getConfirmedCampaignId() == null ? null
                    : campaigns.selectById(draft.getConfirmedCampaignId());
            if (owner != null) {
                if (!owner.equals(draft.getOperatorId())) {
                    throw new CampaignResourceNotFoundException("Draft not found");
                }
                if (campaign != null && !draft.getId().equals(campaign.getSourceDraftId())) {
                    throw new CampaignResourceNotFoundException("Draft not found");
                }
            } else if (campaign == null) {
                // A reviewer can see drafts only after they were submitted for approval.
                throw new CampaignResourceNotFoundException("Draft not found");
            }
            candidates.add(fromDraft(draft, campaign));
        } else if (campaignId != null) {
            if (campaignId <= 0) throw new IllegalArgumentException("invalid_lookup_selector");
            Campaign campaign = campaigns.selectById(campaignId);
            if (campaign == null) throw new CampaignResourceNotFoundException("Campaign not found");
            access.check(campaign.getCreatedBy());
            candidates.add(fromCampaign(campaign));
        } else if (name != null) {
            if (name.isBlank() || name.length() > 128) throw new IllegalArgumentException("invalid_lookup_selector");
            String sql = "SELECT c.id FROM campaign c WHERE CAST(c.name AS BINARY) = CAST(? AS BINARY)"
                    + (excludeCancelledNames ? " AND c.status <> 'CANCELLED'" : "")
                    + (owner == null ? "" : " AND c.created_by = ?")
                    + " ORDER BY c.id DESC LIMIT 5";
            Object[] args = owner == null ? new Object[]{name} : new Object[]{name, owner};
            for (Map<String, Object> row : jdbc.queryForList(sql, args)) {
                candidates.add(fromCampaign(campaigns.selectById(((Number) row.get("id")).longValue())));
            }
        } else {
            String sql = "SELECT c.id FROM campaign c WHERE c.trigger_type = 'SCHEDULED'"
                    + " AND c.status NOT IN ('DRAFT', 'CANCELLED')"
                    + (owner == null ? "" : " AND c.created_by = ?")
                    + " ORDER BY COALESCE(c.last_trigger_at, c.start_time, c.created_at) DESC, c.id DESC LIMIT 5";
            Object[] args = owner == null ? new Object[]{} : new Object[]{owner};
            for (Map<String, Object> row : jdbc.queryForList(sql, args)) {
                candidates.add(fromCampaign(campaigns.selectById(((Number) row.get("id")).longValue())));
            }
        }
        return new LookupResponse(AgentMetricService.metadata("campaign-lookup", List.of()), candidates);
    }

    private LookupCandidate fromCampaign(Campaign c) {
        access.check(c.getCreatedBy());
        CampaignDraft source = c.getSourceDraftId() == null ? null : drafts.selectById(c.getSourceDraftId());
        if (source != null) access.check(source.getOperatorId());
        String executionStatus = latestExecutionStatus(c.getId());
        return new LookupCandidate(c.getId(), source == null ? null : source.getId(), c.getName(),
                c.getChannel(), toOffset(c.getStartTime()), c.getStatus(), c.getApprovalStatus(),
                source == null ? c.getBusinessVersion() : source.getRevision(), executionStatus,
                toOffset(c.getEndTime()), CampaignExecutionWindow.of(c, executionStatus));
    }

    private LookupCandidate fromDraft(CampaignDraft d, Campaign c) {
        if (c != null) {
            LookupCandidate base = fromCampaign(c);
            return new LookupCandidate(base.campaignId(), d.getId(), c.getName(), c.getChannel(),
                    base.scheduledAt(), c.getStatus(), c.getApprovalStatus(), d.getRevision(),
                    base.executionStatus(), base.executionDeadline(), base.executionWindowState());
        }
        CampaignDsl dsl = null;
        try {
            dsl = JsonUtil.fromJson(d.getDslJson(), CampaignDsl.class);
        } catch (RuntimeException ignored) {
            // legacy or malformed rows keep their stored metadata only
        }
        String channel = dsl == null || dsl.getChannel() == null ? "IN_APP" : dsl.getChannel();
        String name = dsl == null || dsl.getCampaignName() == null || dsl.getCampaignName().isBlank()
                ? "Draft " + d.getId() : dsl.getCampaignName();
        return new LookupCandidate(null, d.getId(), name, channel, null, "DRAFT", null, d.getRevision(),
                null, null, null);
    }

    private String latestExecutionStatus(Long campaignId) {
        return executions.selectList(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CampaignExecution>()
                                .eq(CampaignExecution::getCampaignId, campaignId)
                                .orderByDesc(CampaignExecution::getId)
                                .last("LIMIT 1"))
                .stream().findFirst().map(CampaignExecution::getStatus).orElse(null);
    }

    /**
     * 先执行 DSL 校验，再预估汇总人群规模；校验或预估失败转为稳定错误码，不回传内部异常文本。
     */
    @WithSpan("agent-tools.audience-preview")
    public AudienceResponse audience(AudienceRequest request) {
        return audience(request, false);
    }

    @WithSpan("mcp.audience-preview")
    public AudienceResponse externalAudience(AudienceRequest request) {
        return audience(request, true);
    }

    private AudienceResponse audience(AudienceRequest request, boolean distinguishStale) {
        if (request == null || request.dsl() == null) throw new IllegalArgumentException("invalid_campaign_dsl");
        DslValidationResult checked = validator.validate(request.dsl());
        Validation validation = new Validation(checked.isValid(), checked.isNeedsConfirmation(),
                checked.getErrors().isEmpty() ? List.of() : List.of("invalid_campaign_dsl"),
                checked.getMissingFields().stream()
                        .filter(Set.of("promotionFacts", "schedule.sendAt", "messageContent")::contains).toList());
        if (!checked.getErrors().isEmpty()) {
            return new AudienceResponse(AgentMetricService.metadata("audience-preview",
                    List.of("validation_failed")), null, validation);
        }
        AudiencePreviewResult result = previewService.preview(request.dsl());
        boolean failed = result.getWarnings() != null && result.getWarnings().stream()
                .anyMatch(warning -> warning != null && warning.startsWith("preview failed:"));
        boolean truncated = result.getWarnings() != null && result.getWarnings().stream()
                .anyMatch(warning -> warning != null && warning.contains("50000"));
        boolean stale = distinguishStale && failed && result.getWarnings()
                .contains("preview failed: Window metrics are incomplete or stale");
        List<String> warnings = stale ? List.of("profile_stale")
                : failed ? List.of("preview_unavailable")
                : truncated ? List.of("preview_truncated")
                : result.getWarnings() == null || result.getWarnings().isEmpty()
                    ? List.of() : List.of("preview_warning");
        Metadata meta = new Metadata(UUID.randomUUID().toString(), Instant.now(),
                result.getDataVersion(), "audience-preview", warnings);
        return new AudienceResponse(meta, failed || truncated ? null : result.getEstimatedCount(), validation);
    }

    /**
     * 按指标服务的业务时区解释本地时间并转换为 Instant，空值原样保留。
     */
    private Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.atZone(BUSINESS_ZONE).toInstant();
    }

    private OffsetDateTime toOffset(LocalDateTime value) {
        return value == null ? null : value.atZone(BUSINESS_ZONE).toOffsetDateTime();
    }
}
