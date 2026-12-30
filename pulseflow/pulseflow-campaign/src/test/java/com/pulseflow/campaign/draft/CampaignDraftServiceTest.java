package com.pulseflow.campaign.draft;

import com.pulseflow.campaign.config.CampaignConfigWriter;
import com.pulseflow.campaign.dsl.AudienceCondition;
import com.pulseflow.campaign.dsl.AudienceGroup;
import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.dsl.CampaignSchedule;
import com.pulseflow.campaign.dsl.FrequencyCap;
import com.pulseflow.campaign.dsl.PromotionFact;
import com.pulseflow.campaign.exception.CampaignConflictException;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import com.pulseflow.campaign.preview.AudiencePreviewResult;
import com.pulseflow.campaign.preview.AudiencePreviewService;
import com.pulseflow.campaign.validation.CampaignDslValidator;
import com.pulseflow.campaign.validation.CampaignFieldRegistry;
import com.pulseflow.campaign.validation.DslToRuleConverter;
import com.pulseflow.common.util.JsonUtil;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.CampaignRuleMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Unit tests for versioned drafts, preview binding and approval submission. */
class CampaignDraftServiceTest {
    private static CampaignDslValidator validator;
    private static DslToRuleConverter converter;

    private CampaignDraftMapper draftMapper;
    private CampaignMapper campaignMapper;
    private CampaignRuleMapper ruleMapper;
    private AudiencePreviewService previewService;
    private CampaignDraftService draftService;
    private Map<Long, CampaignDraft> draftStore;
    private Map<Long, Campaign> campaignStore;
    private AtomicLong draftIdSeq;
    private AtomicLong campaignIdSeq;

    @BeforeAll
    static void initRegistry() {
        CampaignFieldRegistry registry = new CampaignFieldRegistry();
        registry.init();
        validator = new CampaignDslValidator(registry);
        converter = new DslToRuleConverter(registry);
    }

    @BeforeEach
    void setUp() {
        draftMapper = mock(CampaignDraftMapper.class);
        campaignMapper = mock(CampaignMapper.class);
        ruleMapper = mock(CampaignRuleMapper.class);
        previewService = mock(AudiencePreviewService.class);
        draftStore = new ConcurrentHashMap<>();
        campaignStore = new ConcurrentHashMap<>();
        draftIdSeq = new AtomicLong(100);
        campaignIdSeq = new AtomicLong(200);

        draftService = new CampaignDraftService(draftMapper, campaignMapper,
                new CampaignConfigWriter(campaignMapper, ruleMapper, mock(ApplicationEventPublisher.class)),
                validator, converter);
        ReflectionTestUtils.setField(draftService, "audiencePreviewService", previewService);
        ReflectionTestUtils.setField(draftService, "draftTtlHours", 24);

        when(draftMapper.selectById(any())).thenAnswer(inv -> draftStore.get(inv.<Long>getArgument(0)));
        when(draftMapper.insert(any())).thenAnswer(inv -> {
            CampaignDraft d = inv.getArgument(0);
            d.setId(draftIdSeq.incrementAndGet());
            draftStore.put(d.getId(), d);
            return 1;
        });
        when(draftMapper.updateById(any())).thenAnswer(inv -> {
            CampaignDraft d = inv.getArgument(0);
            draftStore.put(d.getId(), d);
            return 1;
        });
        when(draftMapper.initializeRoot(any())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            CampaignDraft d = draftStore.get(id);
            if (d != null && d.getRootId() == null) d.setRootId(id);
            return 1;
        });
        when(draftMapper.byRequest(any())).thenAnswer(inv -> draftStore.values().stream()
                .filter(d -> inv.getArgument(0).equals(d.getRequestId())).findFirst().orElse(null));
        when(draftMapper.lockRoot(any())).thenAnswer(inv -> {
            CampaignDraft requested = draftStore.get(inv.getArgument(0));
            return requested == null ? null : requested.getRootId();
        });
        when(draftMapper.savePreview(any())).thenReturn(1);
        when(draftMapper.findLatest(any())).thenAnswer(inv -> draftStore.values().stream()
                .filter(d -> inv.getArgument(0).equals(d.getRootId()))
                .max(java.util.Comparator.comparingInt(d -> d.getRevision() == null ? 1 : d.getRevision()))
                .orElse(null));
        when(draftMapper.lockLatest(any())).thenAnswer(inv -> draftStore.values().stream()
                .filter(d -> inv.getArgument(0).equals(d.getRootId()))
                .max(java.util.Comparator.comparingInt(d -> d.getRevision() == null ? 1 : d.getRevision()))
                .orElse(null));
        when(draftMapper.hasWork(any())).thenReturn(false);
        when(draftMapper.cancel(any(), any())).thenAnswer(inv -> {
            Campaign c = campaignStore.get(inv.<Long>getArgument(0));
            if (c != null && ("DRAFT".equals(c.getStatus()) || "ACTIVE".equals(c.getStatus()))) {
                c.setStatus("CANCELLED");
                return 1;
            }
            return 0;
        });
        when(campaignMapper.insert(any())).thenAnswer(inv -> {
            Campaign c = inv.getArgument(0);
            c.setId(campaignIdSeq.incrementAndGet());
            campaignStore.put(c.getId(), c);
            return 1;
        });
        when(campaignMapper.selectById(any())).thenAnswer(inv -> campaignStore.get(inv.<Long>getArgument(0)));
        when(campaignMapper.selectForSummaryUpdate(any())).thenAnswer(inv -> campaignStore.get(inv.<Long>getArgument(0)));
        when(ruleMapper.insert(any())).thenReturn(1);
        when(previewService.preview(any())).thenReturn(AudiencePreviewResult.builder()
                .estimatedCount(120L).dataVersion("window-20261229-0800").calculationMode("SNAPSHOT").build());
    }

    private CampaignDsl validDsl() {
        return CampaignDsl.builder()
                .schemaVersion(1).campaignName("澄露护肤定时召回").objective("RETENTION")
                .audience(AudienceGroup.builder().logic("AND").conditions(new ArrayList<>(List.of(
                        AudienceCondition.builder().field("activeDays7d").operator("GTE")
                                .valueType("INTEGER").value(2).build(),
                        AudienceCondition.builder().field("orderCount30d").operator("EQ")
                                .valueType("INTEGER").value(0).build()))).build())
                .messageContent("澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。")
                .channel("IN_APP")
                .schedule(CampaignSchedule.builder().type("ONCE")
                        .sendAt(OffsetDateTime.now().plusDays(1).toString()).timezone("Asia/Shanghai").build())
                .frequencyCap(FrequencyCap.builder().maxTimes(1).windowHours(24).build())
                .promotionFacts(new ArrayList<>())
                .build();
    }

    private CampaignDsl validDslWithSameSendAt(CampaignDsl source) {
        CampaignDsl copy = JsonUtil.fromJson(JsonUtil.toJson(source), CampaignDsl.class);
        return copy;
    }

    private CampaignDraft persistValidatedDraft(Long operatorId) {
        CampaignDsl dsl = validDsl();
        long id = draftIdSeq.incrementAndGet();
        CampaignDraft draft = CampaignDraft.builder()
                .id(id).rootId(id).revision(1).requestId("req-test-" + id).operatorId(operatorId)
                .sourceText("召回").schemaVersion(1).dslJson(JsonUtil.toJson(dsl))
                .validationStatus("VALIDATED").warningsJson("[]")
                .estimatedAudienceCount(120L).profileDataVersion("window-20261229-0800")
                .previewAt(LocalDateTime.now())
                .createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now())
                .expiresAt(LocalDateTime.now().plusHours(24)).build();
        draftStore.put(id, draft);
        return draft;
    }

    @Test
    void draftOnlyGrantChecksVersionUnderLockAndCannotCancelSubmittedCampaign() {
        CampaignDraft draft = persistValidatedDraft(1024L);
        assertThatThrownBy(() -> draftService.reviseUnconfirmed(draft.getId(), 1024L, "mcp:edit", validDsl(), 2))
                .isInstanceOf(CampaignConflictException.class);
        var submitted = draftService.confirmAndCreate(draft.getId(), 1024L);
        Campaign campaign = campaignStore.get(submitted.campaignId());
        for (String state : List.of("DRAFT", "ACTIVE")) {
            campaign.setStatus(state);
            assertThatThrownBy(() -> draftService.reviseUnconfirmed(draft.getId(), 1024L, "mcp:edit", validDsl(), 1))
                    .isInstanceOf(CampaignConflictException.class);
            assertThat(campaign.getStatus()).isEqualTo(state);
        }
        verify(draftMapper, never()).cancel(any(), any());
        assertThat(draftStore).hasSize(1);
    }

    @Test
    void draftOnlyReplaysBeforeReestimatingAndChecksOriginalIntent() {
        CampaignDsl dsl = validDsl();
        var root = draftService.createDraftResult("mcp:first", 1024L, dsl);
        Long id = root.draft().getId();
        assertThat(root.idempotent()).isFalse();
        assertThat(draftService.createDraftResult("mcp:first", 1024L, dsl).idempotent()).isTrue();
        var revision = draftService.reviseUnconfirmed(id, 1024L, "mcp:second", dsl, 1);
        assertThat(revision.idempotent()).isFalse();
        assertThat(draftService.reviseUnconfirmed(id, 1024L, "mcp:second", dsl, 1).idempotent()).isTrue();
        assertThatThrownBy(() -> draftService.reviseUnconfirmed(id, 1024L, "mcp:third", dsl, 1))
                .isInstanceOf(CampaignConflictException.class);
        assertThatThrownBy(() -> draftService.createDraftResult("mcp:second", 1024L, dsl))
                .isInstanceOf(CampaignConflictException.class);
        verify(previewService, times(2)).preview(any());
        assertThat(draftStore).hasSize(2);
    }

    @Test
    void webCannotForgeMcpRecoveryKey() {
        assertThatThrownBy(() -> draftService.createDraft("mcp:first", 1024L, validDsl()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> draftService.createRevision(1L, 1024L, "McP:second", validDsl()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(draftStore).isEmpty();
    }

    @Test
    void createDraftBindsPreviewAndRoot() {
        CampaignDraft draft = draftService.createDraft("req-1", 1024L, validDsl());
        assertThat(draft.getRootId()).isEqualTo(draft.getId());
        assertThat(draft.getRevision()).isEqualTo(1);
        assertThat(draft.getPreviewAt()).isNotNull();
        assertThat(draft.getEstimatedAudienceCount()).isEqualTo(120L);
        assertThat(draft.getProfileDataVersion()).isEqualTo("window-20261229-0800");
    }

    @Test
    void sameRequestSameContentIsIdempotentAndDifferentContentConflicts() {
        CampaignDsl dsl = validDsl();
        CampaignDraft first = draftService.createDraft("req-1", 1024L, dsl);
        CampaignDraft replay = draftService.createDraft("req-1", 1024L, validDslWithSameSendAt(dsl));
        assertThat(replay.getId()).isEqualTo(first.getId());

        CampaignDsl changed = validDslWithSameSendAt(dsl);
        changed.setCampaignName("另一个名称");
        assertThatThrownBy(() -> draftService.createDraft("req-1", 1024L, changed))
                .isInstanceOf(CampaignConflictException.class);
        assertThatThrownBy(() -> draftService.createDraft("req-1", 2048L, validDslWithSameSendAt(dsl)))
                .isInstanceOf(CampaignForbiddenException.class);
    }

    @Test
    void confirmRequiresFreshSuccessfulPreview() {
        CampaignDraft draft = persistValidatedDraft(1024L);
        draft.setPreviewAt(null);
        assertThatThrownBy(() -> draftService.confirmAndCreate(draft.getId(), 1024L))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("preview_required");

        draft.setPreviewAt(LocalDateTime.now().minusHours(1));
        assertThatThrownBy(() -> draftService.confirmAndCreate(draft.getId(), 1024L))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("preview_stale");

        draft.setPreviewAt(LocalDateTime.now());
        draft.setEstimatedAudienceCount(0L);
        assertThatThrownBy(() -> draftService.confirmAndCreate(draft.getId(), 1024L))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("preview_required");
        verify(campaignMapper, never()).insert(any(Campaign.class));
    }

    @Test
    void confirmCreatesPendingDraftCampaignWithBoundVersion() {
        CampaignDraft draft = persistValidatedDraft(1024L);
        CampaignDraftService.ConfirmResult result = draftService.confirmAndCreate(draft.getId(), 1024L);

        assertThat(result.idempotent()).isFalse();
        Campaign created = campaignStore.get(result.campaignId());
        assertThat(created.getStatus()).isEqualTo("DRAFT");
        assertThat(created.getApprovalStatus()).isEqualTo("PENDING");
        assertThat(created.getBusinessVersion()).isEqualTo(1);
        assertThat(created.getApprovedVersion()).isNull();
        assertThat(created.getSourceDraftId()).isEqualTo(draft.getId());
        assertThat(created.getCreatedBy()).isEqualTo(1024L);
        assertThat(created.getStartTime()).isNotNull();
        assertThat(created.getEndTime()).isEqualTo(created.getStartTime().plusMinutes(60));
        assertThat(created.getMessageTemplate()).isEqualTo("澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。");
        assertThat(created.getDescription()).startsWith("[OBJ:RETENTION]");
        verify(ruleMapper, atLeast(2)).insert(any(CampaignRule.class));
        assertThat(draftStore.get(draft.getId()).getValidationStatus()).isEqualTo("CONFIRMED");
    }

    @Test
    void nonValidatedExpiredAndNonInAppDraftsCannotBeConfirmed() {
        CampaignDraft draft = persistValidatedDraft(1024L);
        draft.setValidationStatus("NEEDS_CONFIRMATION");
        assertThatThrownBy(() -> draftService.confirmAndCreate(draft.getId(), 1024L))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("not VALIDATED");

        CampaignDraft expired = persistValidatedDraft(1024L);
        expired.setExpiresAt(LocalDateTime.now().minusHours(1));
        assertThatThrownBy(() -> draftService.confirmAndCreate(expired.getId(), 1024L))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("expired");

        CampaignDsl push = validDsl();
        push.setChannel("PUSH");
        CampaignDraft pushDraft = persistValidatedDraft(1024L);
        pushDraft.setDslJson(JsonUtil.toJson(push));
        assertThatThrownBy(() -> draftService.confirmAndCreate(pushDraft.getId(), 1024L))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("unsupported_scheduled_channel");
        verify(campaignMapper, never()).insert(any(Campaign.class));
    }

    @Test
    void missingDraftIsNotFound() {
        assertThatThrownBy(() -> draftService.confirmAndCreate(99999L, 1024L))
                .isInstanceOf(CampaignResourceNotFoundException.class);
    }

    @Test
    void reConfirmIsIdempotentAndDifferentOwnerIsRejected() {
        CampaignDraft draft = persistValidatedDraft(1024L);
        CampaignDraftService.ConfirmResult first = draftService.confirmAndCreate(draft.getId(), 1024L);
        CampaignDraftService.ConfirmResult second = draftService.confirmAndCreate(draft.getId(), 1024L);
        assertThat(second.idempotent()).isTrue();
        assertThat(second.campaignId()).isEqualTo(first.campaignId());
        verify(campaignMapper, times(1)).insert(any(Campaign.class));
        assertThatThrownBy(() -> draftService.confirmAndCreate(draft.getId(), 2048L))
                .isInstanceOf(CampaignResourceNotFoundException.class);
    }

    @Test
    void editingConfirmedDraftCreatesNewRevisionAndCancelsOldCampaign() {
        CampaignDraft draft = persistValidatedDraft(1024L);
        CampaignDraftService.ConfirmResult submitted = draftService.confirmAndCreate(draft.getId(), 1024L);
        CampaignDsl changed = validDsl();
        changed.setCampaignName("澄露护肤第二版召回");

        CampaignDraftService.DraftUpdateResult edited =
                draftService.createRevision(draft.getId(), 1024L, "req-edit-1", changed);

        assertThat(edited.draft().getId()).isNotEqualTo(draft.getId());
        assertThat(edited.draft().getRootId()).isEqualTo(draft.getRootId());
        assertThat(edited.draft().getRevision()).isEqualTo(2);
        assertThat(campaignStore.get(submitted.campaignId()).getStatus()).isEqualTo("CANCELLED");
        assertThat(draftStore.get(draft.getId()).getRevision()).isEqualTo(1);

        // Replaying the same edit request returns the existing new revision.
        CampaignDraftService.DraftUpdateResult replay =
                draftService.createRevision(draft.getId(), 1024L, "req-edit-1", changed);
        assertThat(replay.draft().getId()).isEqualTo(edited.draft().getId());
        assertThatThrownBy(() -> draftService.createDraft("req-edit-1", 1024L, changed))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("request_id_conflict");

        // Editing an old revision that was superseded is rejected.
        assertThatThrownBy(() -> draftService.createRevision(draft.getId(), 1024L, null, validDsl()))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("stale_draft_revision");
    }

    @Test
    void editingCampaignWithExecutionWorkIsRejected() {
        CampaignDraft draft = persistValidatedDraft(1024L);
        CampaignDraftService.ConfirmResult submitted = draftService.confirmAndCreate(draft.getId(), 1024L);
        when(draftMapper.hasWork(submitted.campaignId())).thenReturn(true);
        CampaignDsl changed = validDsl();
        changed.setCampaignName("已执行后不允许修改");

        assertThatThrownBy(() -> draftService.createRevision(draft.getId(), 1024L, null, changed))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("campaign_already_executing");
        assertThat(campaignStore.get(submitted.campaignId()).getStatus()).isEqualTo("DRAFT");
        assertThat(draftMapper.findLatest(draft.getRootId()).getId()).isEqualTo(draft.getId());
    }

    @Test
    void refreshPreviewUpdatesOnlyLatestDraft() {
        CampaignDraft draft = persistValidatedDraft(1024L);
        when(previewService.preview(any(CampaignDsl.class))).thenReturn(AudiencePreviewResult.builder()
                .estimatedCount(9L).dataVersion("window-20261229-0900").calculationMode("SNAPSHOT").build());
        CampaignDraftService.DraftUpdateResult refreshed = draftService.refreshPreview(draft.getId(), 1024L);
        assertThat(refreshed.draft().getEstimatedAudienceCount()).isEqualTo(9L);
        assertThat(refreshed.draft().getPreviewAt()).isNotNull();
    }

    @Test
    void refreshDoesNotOverwriteConfirmationRecordedOnTheLockedRevision() {
        CampaignDraft requested = persistValidatedDraft(1024L);
        CampaignDraft locked = CampaignDraft.builder().id(requested.getId()).rootId(requested.getRootId())
                .revision(1).validationStatus("CONFIRMED").confirmedCampaignId(700L).build();
        when(draftMapper.lockLatest(requested.getRootId())).thenReturn(locked);

        assertThatThrownBy(() -> draftService.refreshPreview(requested.getId(), 1024L))
                .isInstanceOf(CampaignConflictException.class).hasMessageContaining("CONFIRMED");
        verify(draftMapper, never()).savePreview(any());
    }
}
