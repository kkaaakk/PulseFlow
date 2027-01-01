package com.pulseflow.campaign.draft;

import com.pulseflow.campaign.config.CampaignConfigWriter;
import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.dsl.DraftStatus;
import com.pulseflow.campaign.dsl.DslValidationResult;
import com.pulseflow.campaign.exception.CampaignConflictException;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import com.pulseflow.campaign.preview.AudiencePreviewResult;
import com.pulseflow.campaign.preview.AudiencePreviewService;
import com.pulseflow.campaign.validation.CampaignDslValidator;
import com.pulseflow.campaign.validation.DslToRuleConverter;
import com.pulseflow.common.util.JsonUtil;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.mapper.CampaignMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Versioned lifecycle for Campaign drafts.
 *
 * <p>Every key edit creates a new immutable revision row sharing the same root. Confirming a
 * revision submits exactly one DRAFT campaign for human approval; approval activates it.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CampaignDraftService {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_REQUEST_ID = 64;
    private static final int MAX_WARNINGS = 20;

    private final CampaignDraftMapper draftMapper;
    private final CampaignMapper campaignMapper;
    private final CampaignConfigWriter campaignConfigs;
    private final CampaignDslValidator validator;
    private final DslToRuleConverter converter;
    @Value("${pulseflow.campaign.draft-ttl-hours:24}")
    private int draftTtlHours;
    @Value("${pulseflow.campaign.preview-max-age-minutes:15}")
    private int previewMaxAgeMinutes = 15;
    @Value("${pulseflow.campaign.execution-window-minutes:60}")
    private int executionWindowMinutes = 60;

    /** Injected separately to preserve the small constructor used by existing unit tests. */
    @Autowired
    private AudiencePreviewService audiencePreviewService;

    /**
     * 校验登录身份与 DSL，幂等创建草稿。同一业务请求号、同一操作员、同一内容返回原草稿；
     * 同号异内容或跨账号复用请求号拒绝。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CampaignDraft createDraft(String requestId, Long operatorId, CampaignDsl dsl) {
        rejectReservedKey(requestId);
        return createDraftResult(requestId, operatorId, dsl).draft();
    }

    /** Report replay even when a concurrent insert wins after our initial read. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DraftWriteResult createDraftResult(String requestId, Long operatorId, CampaignDsl dsl) {
        if (operatorId == null) throw new CampaignForbiddenException("Authentication required");
        if (dsl == null) throw new IllegalArgumentException("dsl is required");
        String safeRequestId = safeRequestId(requestId);
        CampaignDraft existing = draftMapper.byRequest(safeRequestId);
        if (existing != null) return new DraftWriteResult(replayRoot(existing, operatorId, dsl), true);
        DslValidationResult validation = validator.validate(dsl);
        AudiencePreviewResult preview = validation.isValid() && audiencePreviewService != null
                ? audiencePreviewService.preview(dsl) : null;
        try {
            return new DraftWriteResult(insertDraft(safeRequestId, operatorId, null, dsl,
                    validation, preview, 1, null), false);
        } catch (DuplicateKeyException concurrent) {
            CampaignDraft winner = draftMapper.byRequest(safeRequestId);
            if (winner != null) return new DraftWriteResult(replayRoot(winner, operatorId, dsl), true);
            throw concurrent;
        }
    }

    /**
     * Persist a validated DSL as a new draft root. Used by the proposal-to-draft transition.
     */
    @Transactional
    public CampaignDraft createDraft(String requestId, Long operatorId,
                                     String sourceText, CampaignDsl dsl,
                                     DslValidationResult validation,
                                     AudiencePreviewResult preview) {
        rejectReservedKey(requestId);
        String safeRequestId = safeRequestId(requestId);
        CampaignDraft existing = draftMapper.byRequest(safeRequestId);
        if (existing != null) return replayRoot(existing, operatorId, dsl);
        try {
            return insertDraft(safeRequestId, operatorId, sourceText, dsl, validation, preview, 1, null);
        } catch (DuplicateKeyException concurrent) {
            CampaignDraft winner = draftMapper.byRequest(safeRequestId);
            if (winner != null) return replayRoot(winner, operatorId, dsl);
            throw concurrent;
        }
    }

    /**
     * 修改草稿关键内容：在根行锁内生成新的不可变版本，旧版本及旧活动授权同时失效。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DraftUpdateResult createRevision(Long draftId, Long operatorId, String requestId, CampaignDsl newDsl) {
        rejectReservedKey(requestId);
        return revise(draftId, operatorId, requestId, newDsl, null);
    }

    /** A draft-only grant must never cancel, replace or update a submitted campaign. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DraftWriteResult reviseUnconfirmed(Long draftId, Long operatorId, String requestId,
                                             CampaignDsl dsl, int expectedRevision) {
        var result = revise(draftId, operatorId, requestId, dsl, expectedRevision);
        return new DraftWriteResult(result.draft(), result.idempotent());
    }

    private DraftUpdateResult revise(Long draftId, Long operatorId, String requestId, CampaignDsl newDsl,
                                     Integer expectedUnconfirmedRevision) {
        if (operatorId == null) throw new CampaignForbiddenException("Authentication required");
        if (newDsl == null) throw new IllegalArgumentException("dsl is required");
        String safeRequestId = requestId == null || requestId.isBlank() ? null : requireRequestId(requestId);
        CampaignDraft requested = lockOwnedDraft(draftId, operatorId);
        if (expectedUnconfirmedRevision != null && !expectedUnconfirmedRevision.equals(requested.getRevision())) {
            throw new CampaignConflictException("stale_draft_revision");
        }
        if (safeRequestId != null) {
            CampaignDraft existing = draftMapper.byRequest(safeRequestId);
            if (existing != null) {
                return revisionReplay(requested, existing, operatorId, newDsl);
            }
        }
        CampaignDraft base = requireLatest(requested);
        if (expectedUnconfirmedRevision != null && (base.getConfirmedCampaignId() != null
                || !DraftStatus.VALIDATED.name().equals(base.getValidationStatus()))) {
            throw new CampaignConflictException("not_unconfirmed_draft");
        }
        if (DraftStatus.EXPIRED.name().equals(base.getValidationStatus()) || isExpired(base)) {
            throw new CampaignConflictException("Draft " + draftId + " is expired");
        }
        Campaign oldCampaign = null;
        if (base.getConfirmedCampaignId() != null) {
            oldCampaign = campaignMapper.selectForSummaryUpdate(base.getConfirmedCampaignId());
            if (oldCampaign != null) {
                if (draftMapper.hasWork(oldCampaign.getId())) {
                    throw new CampaignConflictException("campaign_already_executing");
                }
                if (!"DRAFT".equals(oldCampaign.getStatus()) && !"ACTIVE".equals(oldCampaign.getStatus())) {
                    throw new CampaignConflictException("campaign_not_editable");
                }
            }
        }

        DslValidationResult validation = validator.validate(newDsl);
        AudiencePreviewResult preview = validation.isValid() && audiencePreviewService != null
                ? audiencePreviewService.preview(newDsl) : null;
        String nextRequestId = safeRequestId == null ? UUID.randomUUID().toString() : safeRequestId;
        CampaignDraft created;
        try {
            created = insertDraft(nextRequestId, operatorId, base.getSourceText(), newDsl,
                    validation, preview, base.getRevision() + 1, base.getRootId());
        } catch (DuplicateKeyException concurrent) {
            CampaignDraft winner = draftMapper.byRequest(nextRequestId);
            if (winner == null) throw concurrent;
            return revisionReplay(requested, winner, operatorId, newDsl);
        }
        if (oldCampaign != null && draftMapper.cancel(oldCampaign.getId(), base.getId()) != 1) {
            throw new CampaignConflictException("campaign_not_editable");
        }
        log.info("Draft {} revision {} created from {} (root {})", created.getId(), created.getRevision(),
                base.getId(), base.getRootId());
        return new DraftUpdateResult(created, validation, false);
    }

    /**
     * 兼容入口：不带请求号的修改生成新版本。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DraftUpdateResult updateDraft(Long draftId, Long operatorId, CampaignDsl newDsl) {
        return createRevision(draftId, operatorId, null, newDsl);
    }

    /**
     * Recalculate the audience preview for the latest, unconfirmed draft.
     */
    @Transactional
    public DraftUpdateResult refreshPreview(Long draftId, Long operatorId) {
        CampaignDraft draft = requireLatest(lockOwnedDraft(draftId, operatorId));
        if (draft.getConfirmedCampaignId() != null || DraftStatus.CONFIRMED.name().equals(draft.getValidationStatus())) {
            throw new CampaignConflictException("Cannot refresh a CONFIRMED draft");
        }
        if (isExpired(draft)) {
            throw new CampaignConflictException("Draft " + draftId + " is expired");
        }
        if (audiencePreviewService == null) {
            throw new IllegalStateException("Audience preview service is not available");
        }

        CampaignDsl dsl = parseDsl(draft);
        DslValidationResult validation = validator.validate(dsl);
        AudiencePreviewResult preview = null;
        if (validation.isValid()) {
            try {
                preview = audiencePreviewService.preview(dsl);
            } catch (RuntimeException e) {
                log.warn("Audience preview refresh failed for draft {}: {}", draftId, e.getClass().getSimpleName());
                preview = AudiencePreviewResult.builder()
                        .calculationMode("SNAPSHOT")
                        .warnings(List.of("preview failed: query unavailable"))
                        .build();
            }
        }
        LocalDateTime now = LocalDateTime.now();
        boolean estimated = preview != null && preview.getEstimatedCount() != null;
        draft.setSchemaVersion(dsl.getSchemaVersion() == null ? 1 : dsl.getSchemaVersion());
        draft.setValidationStatus(pickStatus(validation).name());
        draft.setValidationErrorsJson(validation.getErrors().isEmpty()
                ? null : JsonUtil.toJson(validation.getErrors()));
        draft.setWarningsJson(JsonUtil.toJson(combinedWarnings(validation, preview)));
        draft.setEstimatedAudienceCount(estimated ? preview.getEstimatedCount() : null);
        draft.setProfileDataVersion(estimated ? preview.getDataVersion() : null);
        draft.setPreviewAt(estimated ? now : null);
        draft.setUpdatedAt(now);
        if (draftMapper.savePreview(draft) != 1) {
            throw new CampaignConflictException("stale_draft_revision");
        }
        return new DraftUpdateResult(draft, validation, false);
    }

    /**
     * 提交当前版本用于人工审批：校验最新版本、预估有效性、时效和执行时间后，
     * 在同一事务内创建 DRAFT 待审批活动。重复提交同一版本返回既有活动。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ConfirmResult confirmAndCreate(Long draftId, Long operatorId) {
        if (operatorId == null) throw new CampaignForbiddenException("Authentication required");
        CampaignDraft draft = requireLatest(lockOwnedDraft(draftId, operatorId));
        if (DraftStatus.CONFIRMED.name().equals(draft.getValidationStatus())
                && draft.getConfirmedCampaignId() != null) {
            Campaign existing = campaignMapper.selectById(draft.getConfirmedCampaignId());
            if (existing != null && draft.getId().equals(existing.getSourceDraftId())) {
                return new ConfirmResult(existing.getId(), draft.getId(), true);
            }
            throw new CampaignConflictException("draft_campaign_link_broken");
        }
        LocalDateTime now = LocalDateTime.now();
        if (DraftStatus.EXPIRED.name().equals(draft.getValidationStatus()) || isExpired(draft)) {
            throw new CampaignConflictException("Draft " + draftId + " is expired");
        }
        if (!DraftStatus.VALIDATED.name().equals(draft.getValidationStatus())) {
            throw new CampaignConflictException("Draft " + draftId + " is not VALIDATED (current="
                    + draft.getValidationStatus() + ")");
        }
        CampaignDsl dsl = parseDsl(draft);
        DslValidationResult reValidation = validator.validate(dsl);
        if (!reValidation.isValid() || reValidation.isNeedsConfirmation()) {
            throw new CampaignConflictException("Draft failed re-validation");
        }
        if (!"IN_APP".equals(dsl.getChannel())) {
            throw new CampaignConflictException("unsupported_scheduled_channel");
        }
        if (!"Asia/Shanghai".equals(dsl.getSchedule().getTimezone())) {
            throw new CampaignConflictException("unsupported_timezone");
        }
        if (draft.getEstimatedAudienceCount() == null || draft.getEstimatedAudienceCount() <= 0
                || draft.getPreviewAt() == null || draft.getProfileDataVersion() == null) {
            throw new CampaignConflictException("preview_required");
        }
        if (draft.getPreviewAt().isBefore(now.minusMinutes(Math.max(previewMaxAgeMinutes, 1)))) {
            throw new CampaignConflictException("preview_stale");
        }
        List<String> warnings = warnings(draft);
        if (warnings.stream().anyMatch(w -> w != null && (w.startsWith("preview failed") || w.contains("50000")))) {
            throw new CampaignConflictException("preview_incomplete");
        }
        OffsetDateTime sendAt;
        try {
            sendAt = OffsetDateTime.parse(dsl.getSchedule().getSendAt());
        } catch (RuntimeException e) {
            throw new CampaignConflictException("invalid_send_at");
        }
        LocalDateTime sendAtLocal = sendAt.atZoneSameInstant(BUSINESS_ZONE).toLocalDateTime();
        if (!sendAtLocal.isAfter(now)) {
            throw new CampaignConflictException("send_at_in_past");
        }
        String message = finalMessage(dsl);
        if (message == null || message.isBlank()) {
            throw new CampaignConflictException("message_content_required");
        }

        Campaign campaign = Campaign.builder()
                .name(dsl.getCampaignName())
                .description("[OBJ:" + dsl.getObjective() + "] " + buildDescription(dsl))
                .triggerType("SCHEDULED")
                .channel(dsl.getChannel())
                .messageTemplate(message)
                .createdBy(operatorId)
                .userDailyLimit(pickDailyLimit(dsl))
                .campaignWeeklyLimit(pickWeeklyLimit(dsl))
                .status("DRAFT")
                .startTime(sendAtLocal)
                .endTime(sendAtLocal.plusMinutes(Math.max(executionWindowMinutes, 1)))
                .nextTriggerAt(sendAtLocal)
                .sourceDraftId(draft.getId())
                .businessVersion(draft.getRevision() == null ? 1 : draft.getRevision())
                .approvalStatus("PENDING")
                .build();
        List<CampaignRule> rules = converter.convert(dsl).stream()
                .map(rule -> CampaignRule.builder()
                        .ruleName(rule.ruleName())
                        .ruleType(rule.ruleType())
                        .ruleConfig(rule.ruleConfigJson())
                        .build())
                .toList();
        try {
            campaignConfigs.createCampaign(campaign, rules);
        } catch (DuplicateKeyException duplicate) {
            throw new CampaignConflictException("draft_already_submitted");
        }

        draft.setValidationStatus(DraftStatus.CONFIRMED.name());
        draft.setConfirmedCampaignId(campaign.getId());
        draft.setConfirmedAt(now);
        draft.setUpdatedAt(now);
        if (draftMapper.updateById(draft) != 1) {
            throw new CampaignConflictException("stale_draft_revision");
        }

        log.info("Campaign draft {} revision {} submitted for approval as campaign {}", draftId,
                draft.getRevision(), campaign.getId());
        return new ConfirmResult(campaign.getId(), draft.getId(), false);
    }

    /**
     * 按 ID 加载草稿并校验当前操作员归属。
     */
    public CampaignDraft loadDraft(Long draftId, Long operatorId) {
        CampaignDraft draft = loadDraftOrThrow(draftId);
        requireDraftOwner(draft, operatorId);
        return draft;
    }

    /**
     * 在调用者可见范围内查询草稿及审批状态；运营只见本人，审批人可见已提交审批的草稿。
     */
    public List<CampaignDraftMapper.View> visibleDrafts(Long actorId, boolean reviewer, Long draftId) {
        return draftMapper.visible(actorId, reviewer, draftId);
    }

    // ---------- helpers ----------

    private CampaignDraft insertDraft(String requestId, Long operatorId, String sourceText, CampaignDsl dsl,
                                      DslValidationResult validation, AudiencePreviewResult preview,
                                      int revision, Long rootId) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expiresAt = now.plusHours(draftTtlHours > 0 ? draftTtlHours : 24);
        boolean estimated = preview != null && preview.getEstimatedCount() != null;
        CampaignDraft draft = CampaignDraft.builder()
                .requestId(requestId)
                .rootId(rootId)
                .revision(revision)
                .previewAt(estimated ? now : null)
                .operatorId(operatorId)
                .sourceText(sourceText == null ? "" : sourceText)
                .schemaVersion(dsl.getSchemaVersion() == null ? 1 : dsl.getSchemaVersion())
                .dslJson(JsonUtil.toJson(dsl))
                .validationStatus(pickStatus(validation).name())
                .validationErrorsJson(validation.getErrors().isEmpty() ? null : JsonUtil.toJson(validation.getErrors()))
                .warningsJson(JsonUtil.toJson(combinedWarnings(validation, preview)))
                .estimatedAudienceCount(estimated ? preview.getEstimatedCount() : null)
                .profileDataVersion(estimated ? preview.getDataVersion() : null)
                .createdAt(now)
                .updatedAt(now)
                .expiresAt(expiresAt)
                .build();
        draftMapper.insert(draft);
        if (rootId == null) {
            if (draftMapper.initializeRoot(draft.getId()) != 1) {
                throw new IllegalStateException("Unable to initialize draft root");
            }
            draft.setRootId(draft.getId());
        }
        log.info("Campaign draft saved: id={}, rootId={}, revision={}, requestId={}, status={}",
                draft.getId(), draft.getRootId(), draft.getRevision(), requestId, draft.getValidationStatus());
        return draft;
    }

    /** Same request must identify the same operator and the same content; never a silent overwrite. */
    private CampaignDraft replayRoot(CampaignDraft existing, Long operatorId, CampaignDsl dsl) {
        CampaignDraft matched = replay(existing, operatorId, dsl);
        if (!matched.getId().equals(matched.getRootId())) {
            throw new CampaignConflictException("request_id_conflict");
        }
        return matched;
    }

    private DraftUpdateResult revisionReplay(CampaignDraft requested, CampaignDraft existing, Long operatorId,
                                             CampaignDsl dsl) {
        CampaignDraft matched = replay(existing, operatorId, dsl);
        if (!requested.getRootId().equals(matched.getRootId())
                || matched.getRevision() != requested.getRevision() + 1) {
            throw new CampaignConflictException("request_id_conflict");
        }
        return new DraftUpdateResult(matched, validator.validate(parseDsl(matched)), true);
    }

    private CampaignDraft replay(CampaignDraft existing, Long operatorId, CampaignDsl dsl) {
        if (existing.getOperatorId() == null || !existing.getOperatorId().equals(operatorId)) {
            throw new CampaignForbiddenException("request_id_forbidden");
        }
        String presented;
        try {
            presented = JsonUtil.toJson(dsl);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("dsl is required");
        }
        String stored;
        try {
            stored = JsonUtil.toJson(parseDsl(existing));
        } catch (RuntimeException e) {
            throw new CampaignConflictException("request_id_conflict");
        }
        if (!stored.equals(presented)) throw new CampaignConflictException("request_id_conflict");
        return existing;
    }

    // MySQL request_id may use a case-insensitive collation. Don't allow Web callers to
    // claim the external namespace or forge a recovery result before an MCP request.
    private void rejectReservedKey(String requestId) {
        if (requestId != null && requestId.regionMatches(true, 0, "mcp:", 0, 4)) {
            throw new IllegalArgumentException("reserved request id");
        }
    }

    private String safeRequestId(String requestId) {
        if (requestId == null || requestId.isBlank()) return UUID.randomUUID().toString();
        return requireRequestId(requestId);
    }

    private String requireRequestId(String requestId) {
        if (requestId.length() > MAX_REQUEST_ID) throw new IllegalArgumentException("request id too long");
        if (!requestId.matches("[A-Za-z0-9_.:-]{1,64}")) throw new IllegalArgumentException("invalid request id");
        return requestId;
    }

    private CampaignDraft loadDraftOrThrow(Long draftId) {
        CampaignDraft draft = draftMapper.selectById(draftId);
        if (draft == null) {
            throw new CampaignResourceNotFoundException("Draft not found: " + draftId);
        }
        return draft;
    }

    private CampaignDraft lockOwnedDraft(Long draftId, Long operatorId) {
        if (operatorId == null) throw new CampaignForbiddenException("Authentication required");
        Long root = draftMapper.lockRoot(draftId);
        if (root == null) throw new CampaignResourceNotFoundException("Draft not found: " + draftId);
        CampaignDraft draft = loadDraftOrThrow(draftId);
        requireDraftOwner(draft, operatorId);
        return draft;
    }

    private CampaignDraft requireLatest(CampaignDraft requested) {
        CampaignDraft latest = draftMapper.lockLatest(requested.getRootId());
        if (latest == null || !latest.getId().equals(requested.getId())) {
            throw new CampaignConflictException("stale_draft_revision");
        }
        return latest;
    }

    /** The owner must be recorded and match; ownerless legacy drafts are no longer accessible. */
    private void requireDraftOwner(CampaignDraft draft, Long operatorId) {
        if (operatorId == null) throw new CampaignForbiddenException("Authentication required");
        if (draft.getOperatorId() == null || !operatorId.equals(draft.getOperatorId())) {
            throw new CampaignResourceNotFoundException("Draft not found: " + draft.getId());
        }
    }

    private CampaignDsl parseDsl(CampaignDraft draft) {
        return JsonUtil.fromJson(draft.getDslJson(), CampaignDsl.class);
    }

    private List<String> warnings(CampaignDraft draft) {
        if (draft.getWarningsJson() == null) return List.of();
        try {
            List<String> parsed = JsonUtil.fromJson(draft.getWarningsJson(), List.class);
            return parsed == null ? List.of() : parsed;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private DraftStatus pickStatus(DslValidationResult v) {
        if (v.isValid()) return DraftStatus.VALIDATED;
        if (v.isNeedsConfirmation()) return DraftStatus.NEEDS_CONFIRMATION;
        return DraftStatus.INVALID;
    }

    private List<String> combinedWarnings(DslValidationResult v, AudiencePreviewResult p) {
        List<String> out = new ArrayList<>(v.getWarnings());
        if (p != null && p.getWarnings() != null) out.addAll(p.getWarnings());
        return out.size() > MAX_WARNINGS ? out.subList(0, MAX_WARNINGS) : out;
    }

    private boolean isExpired(CampaignDraft draft) {
        return draft.getExpiresAt() != null && LocalDateTime.now().isAfter(draft.getExpiresAt());
    }

    private int pickDailyLimit(CampaignDsl dsl) {
        if (dsl.getFrequencyCap() == null) return 3;
        Integer window = dsl.getFrequencyCap().getWindowHours();
        Integer max = dsl.getFrequencyCap().getMaxTimes();
        if (window != null && window <= 24) return max == null ? 3 : max;
        return 3;
    }

    private int pickWeeklyLimit(CampaignDsl dsl) {
        if (dsl.getFrequencyCap() == null) return 1;
        Integer window = dsl.getFrequencyCap().getWindowHours();
        Integer max = dsl.getFrequencyCap().getMaxTimes();
        if (window != null && window > 24 && window <= 168) return max == null ? 1 : max;
        return 1;
    }

    private String buildDescription(CampaignDsl dsl) {
        StringBuilder sb = new StringBuilder();
        if (dsl.getAudience() != null && dsl.getAudience().getConditions() != null) {
            sb.append("audience(").append(dsl.getAudience().getLogic()).append(",")
                    .append(dsl.getAudience().getConditions().size()).append(" conditions); ");
        }
        if (dsl.getPromotionFacts() != null && !dsl.getPromotionFacts().isEmpty()) {
            sb.append("promotion=").append(dsl.getPromotionFacts().size()).append(" fact(s)");
        }
        return sb.toString().trim();
    }

    /** The exact text approved is the text stored on the campaign and copied to every task. */
    private String finalMessage(CampaignDsl dsl) {
        if (dsl.getMessageContent() != null) return dsl.getMessageContent();
        if (dsl.getPromotionFacts() == null || dsl.getPromotionFacts().isEmpty()) return null;
        var first = dsl.getPromotionFacts().get(0);
        if (first.getThreshold() != null && first.getDiscount() != null) {
            return "满" + first.getThreshold().intValue() + "减" + first.getDiscount().intValue();
        }
        return first.getDescription();
    }

    public record DraftWriteResult(CampaignDraft draft, boolean idempotent) {}

    public record DraftUpdateResult(CampaignDraft draft, DslValidationResult validation, boolean idempotent) {}

    public record ConfirmResult(Long campaignId, Long draftId, boolean idempotent) {}
}
