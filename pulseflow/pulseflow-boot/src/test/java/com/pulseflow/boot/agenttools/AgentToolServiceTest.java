package com.pulseflow.boot.agenttools;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pulseflow.boot.agenttools.AgentToolDtos.AudienceRequest;
import com.pulseflow.boot.agenttools.AgentToolDtos.AudienceResponse;
import com.pulseflow.boot.agenttools.AgentToolDtos.PerformanceResponse;
import com.pulseflow.campaign.analytics.CampaignPerformanceSummary;
import com.pulseflow.campaign.analytics.CampaignPerformanceSummaryMapper;
import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.dsl.DslValidationResult;
import com.pulseflow.campaign.preview.AudiencePreviewResult;
import com.pulseflow.campaign.preview.AudiencePreviewService;
import com.pulseflow.campaign.validation.CampaignDslValidator;
import com.pulseflow.entity.Campaign;
import com.pulseflow.mapper.CampaignMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AgentToolServiceTest {
    private final CampaignMapper campaigns = mock(CampaignMapper.class);
    private final com.pulseflow.campaign.analytics.PerformanceSummaryCalculator calculator = mock(com.pulseflow.campaign.analytics.PerformanceSummaryCalculator.class);
    private final CampaignDslValidator validator = mock(CampaignDslValidator.class);
    private final AudiencePreviewService preview = mock(AudiencePreviewService.class);
    private final com.pulseflow.campaign.draft.CampaignDraftMapper drafts = mock(com.pulseflow.campaign.draft.CampaignDraftMapper.class);
    private final com.pulseflow.mapper.AttributionRecordMapper attributions = mock(com.pulseflow.mapper.AttributionRecordMapper.class);
    private final com.pulseflow.mapper.DeliveryTaskMapper tasks = mock(com.pulseflow.mapper.DeliveryTaskMapper.class);
    private final com.pulseflow.mapper.CampaignExecutionMapper executions = mock(com.pulseflow.mapper.CampaignExecutionMapper.class);
    private final org.springframework.jdbc.core.JdbcTemplate jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    private final com.pulseflow.boot.web.CampaignAccess access = adminAccess();
    private final AgentToolService service = new AgentToolService(campaigns, calculator, validator, preview,
            drafts, attributions, tasks, executions, jdbc, access);

    private static com.pulseflow.boot.web.CampaignAccess adminAccess() {
        var properties = new com.pulseflow.boot.web.LocalAuthProperties();
        properties.setAdminPassword("agent-tool-test-admin");
        var created = new com.pulseflow.boot.web.CampaignAccess(properties);
        created.bind(properties.getAdminId());
        return created;
    }

    /**
     * 验证绩效接口读取预计算结果而不触发业务写入。
     */
    @Test
    void performanceReadsCalculatorSummaryWithoutWriting() {
        when(campaigns.selectById(9L)).thenReturn(Campaign.builder().id(9L).build());
        when(executions.selectList(any())).thenReturn(List.of());
        when(calculator.readCurrent(9L)).thenReturn(
                CampaignPerformanceSummary.builder().campaignId(9L).sentCount(100L)
                        .deliveredCount(80L).clickedCount(16L).convertedCount(4L)
                        .clickRate(new BigDecimal("0.2000"))
                        .calculatedAt(LocalDateTime.parse("2026-09-01T10:00:00")).build());
        PerformanceResponse response = service.performance(9L);
        assertThat(response.available()).isTrue();
        assertThat(response.clickRate()).isEqualByComparingTo("0.2000");
        assertThat(response.metadata().dataVersion()).startsWith("campaign-summary:");
        verify(calculator).readCurrent(9L);
        org.mockito.Mockito.verify(calculator, org.mockito.Mockito.never()).compute(any());
        verifyNoInteractions(validator, preview);
    }

    /**
     * 验证人群接口复用 DSL 校验器，且不回显不安全警告文本。
     */
    @Test
    void audienceRunsExistingValidatorAndDoesNotEchoUnsafeWarning() {
        CampaignDsl dsl = CampaignDsl.builder().build();
        when(validator.validate(dsl)).thenReturn(DslValidationResult.ok(List.of()));
        when(preview.preview(dsl)).thenReturn(AudiencePreviewResult.builder()
                .estimatedCount(42L).dataVersion("profile-v1")
                .warnings(List.of("no active users"))
                .build());
        AudienceResponse response = service.audience(new AudienceRequest(dsl));
        assertThat(response.estimatedCount()).isEqualTo(42);
        assertThat(response.validation().valid()).isTrue();
        assertThat(response.metadata().warnings()).containsExactly("preview_warning");
        verify(validator).validate(dsl);
        verify(preview).preview(dsl);
    }

    /**
     * 验证预估失败标记为不可用，不把零当作权威人数。
     */
    @Test
    void failedPreviewDoesNotPretendZeroIsAnAuthoritativeCount() {
        CampaignDsl dsl = CampaignDsl.builder().build();
        when(validator.validate(dsl)).thenReturn(DslValidationResult.ok(List.of()));
        when(preview.preview(dsl)).thenReturn(AudiencePreviewResult.builder()
                .warnings(List.of("preview failed: raw sensitive detail"))
                .build());
        AudienceResponse response = service.audience(new AudienceRequest(dsl));
        assertThat(response.estimatedCount()).isNull();
        assertThat(response.metadata().warnings()).containsExactly("preview_unavailable");
        assertThat(response.toString()).doesNotContain("raw sensitive detail");
    }

    /**
     * 验证 DSL 无效时不继续执行人群预估。
     */
    @Test
    void externalPreviewDistinguishesStaleOrIncompleteProfilesAndKeepsAgentContract() {
        CampaignDsl dsl = CampaignDsl.builder().build();
        when(validator.validate(dsl)).thenReturn(DslValidationResult.ok(List.of()));
        when(preview.preview(dsl)).thenReturn(AudiencePreviewResult.builder()
                .warnings(List.of("preview failed: Window metrics are incomplete or stale")).build());
        var response = service.externalAudience(new AudienceRequest(dsl));
        assertThat(response.estimatedCount()).isNull();
        assertThat(response.metadata().warnings()).containsExactly("profile_stale");
        assertThat(service.audience(new AudienceRequest(dsl)).metadata().warnings())
                .containsExactly("preview_unavailable");
    }

    @Test
    void invalidAudienceSkipsPreview() {
        CampaignDsl dsl = CampaignDsl.builder().build();
        when(validator.validate(dsl)).thenReturn(DslValidationResult.invalid(List.of("unsafe value")));
        AudienceResponse response = service.audience(new AudienceRequest(dsl));
        assertThat(response.estimatedCount()).isNull();
        assertThat(response.validation().errors()).containsExactly("invalid_campaign_dsl");
        assertThat(response.toString()).doesNotContain("unsafe value");
        verifyNoInteractions(preview);
    }

    /**
     * 验证预估扫描达到上限时返回未知人数与截断警告，不能声称全量精确结果。
     */
    @Test
    void truncatedPreviewReturnsNullCountWithTruncatedWarning() {
        CampaignDsl dsl = CampaignDsl.builder().build();
        when(validator.validate(dsl)).thenReturn(DslValidationResult.ok(List.of()));
        when(preview.preview(dsl)).thenReturn(AudiencePreviewResult.builder()
                .warnings(List.of("preview limited to 50000 enabled accounts")).build());
        AudienceResponse response = service.audience(new AudienceRequest(dsl));
        assertThat(response.estimatedCount()).isNull();
        assertThat(response.metadata().warnings()).containsExactly("preview_truncated");
    }

    /**
     * 验证活动定位返回来源草稿版本、审批与执行状态，并按授权范围拒绝越权活动。
     */
    @Test
    void lookupByCampaignIdReturnsBoundedCandidateAndEnforcesOwnerScope() {
        Campaign campaign = Campaign.builder().id(77L).name("澄露护肤定时召回").channel("IN_APP")
                .status("ACTIVE").approvalStatus("APPROVED").createdBy(1024L).sourceDraftId(88L)
                .startTime(LocalDateTime.parse("2026-12-30T10:00:00"))
                .endTime(LocalDateTime.parse("2026-12-30T10:37:00")).build();
        when(campaigns.selectById(77L)).thenReturn(campaign);
        com.pulseflow.campaign.draft.CampaignDraft source = com.pulseflow.campaign.draft.CampaignDraft.builder()
                .id(88L).revision(2).build();
        when(drafts.selectById(88L)).thenReturn(source);
        when(executions.selectList(any())).thenReturn(List.of(
                com.pulseflow.entity.CampaignExecution.builder().status("DONE").build()));

        var response = service.lookup(77L, null, null, false);
        assertThat(response.metadata().source()).isEqualTo("campaign-lookup");
        assertThat(response.candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.campaignId()).isEqualTo(77L);
            assertThat(candidate.draftId()).isEqualTo(88L);
            assertThat(candidate.revision()).isEqualTo(2);
            assertThat(candidate.status()).isEqualTo("ACTIVE");
            assertThat(candidate.approvalStatus()).isEqualTo("APPROVED");
            assertThat(candidate.executionStatus()).isEqualTo("DONE");
            assertThat(candidate.scheduledAt()).isNotNull();
            assertThat(candidate.executionDeadline().toString()).isEqualTo("2026-12-30T10:37+08:00");
            assertThat(candidate.executionWindowState()).isNull();
        });

        var properties = new com.pulseflow.boot.web.LocalAuthProperties();
        var operatorAccess = new com.pulseflow.boot.web.CampaignAccess(properties);
        operatorAccess.bind(properties.getOperatorId());
        var operatorService = new AgentToolService(campaigns, calculator, validator, preview,
                drafts, attributions, tasks, executions, jdbc, operatorAccess);
        campaign.setCreatedBy(9999L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> operatorService.lookup(77L, null, null, false))
                .isInstanceOf(com.pulseflow.campaign.exception.CampaignResourceNotFoundException.class);
    }

    /**
     * 验证绩效响应补充初始预估、审批状态、创建任务数和归因记录数，并标记为暂定。
     */
    @Test
    void performanceReturnsEstimateApprovalAndRecordCounts() {
        Campaign campaign = Campaign.builder().id(9L).status("ACTIVE").approvalStatus("APPROVED")
                .createdBy(1024L).sourceDraftId(88L).build();
        when(campaigns.selectById(9L)).thenReturn(campaign);
        when(drafts.selectById(88L)).thenReturn(com.pulseflow.campaign.draft.CampaignDraft.builder()
                .id(88L).estimatedAudienceCount(100L)
                .previewAt(LocalDateTime.parse("2026-12-29T08:00:00")).build());
        when(executions.selectList(any())).thenReturn(List.of(
                com.pulseflow.entity.CampaignExecution.builder().status("DONE").build()));
        when(tasks.selectCount(any())).thenReturn(80L);
        when(attributions.countValidAttributions(9L)).thenReturn(4L);
        when(calculator.readCurrent(9L)).thenReturn(CampaignPerformanceSummary.builder()
                .campaignId(9L).sentCount(70L).deliveredCount(60L).clickedCount(12L).convertedCount(3L)
                .calculatedAt(LocalDateTime.parse("2026-12-29T09:00:00")).build());

        PerformanceResponse response = service.performance(9L);
        assertThat(response.estimatedAudienceCount()).isEqualTo(100L);
        assertThat(response.previewAt()).isNotNull();
        assertThat(response.executionStatus()).isEqualTo("DONE");
        assertThat(response.approvalStatus()).isEqualTo("APPROVED");
        assertThat(response.attributedConversions()).isEqualTo(4L);
        assertThat(response.taskCount()).isEqualTo(80L);
        assertThat(response.status()).isEqualTo("ACTIVE");
        assertThat(response.maturity()).isEqualTo("PROVISIONAL");
    }
}
