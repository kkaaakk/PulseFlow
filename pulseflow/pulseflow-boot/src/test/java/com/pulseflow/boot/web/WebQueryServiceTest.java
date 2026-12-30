package com.pulseflow.boot.web;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.UserEvent;
import com.pulseflow.entity.UserProfile;
import com.pulseflow.entity.UserTag;
import com.pulseflow.mapper.AttributionRecordMapper;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.CampaignRuleMapper;
import com.pulseflow.mapper.ClickEventMapper;
import com.pulseflow.mapper.DeliveryTaskMapper;
import com.pulseflow.mapper.UserEventMapper;
import com.pulseflow.mapper.UserProfileMapper;
import com.pulseflow.mapper.UserTagMapper;
import com.pulseflow.profile.service.ProfileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RedissonClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebQueryServiceTest {

    @Mock private CampaignMapper campaignMapper;
    @Mock private CampaignRuleMapper campaignRuleMapper;
    @Mock private DeliveryTaskMapper deliveryTaskMapper;
    @Mock private ClickEventMapper clickEventMapper;
    @Mock private AttributionRecordMapper attributionRecordMapper;
    @Mock private UserProfileMapper userProfileMapper;
    @Mock private UserEventMapper userEventMapper;
    @Mock private UserTagMapper userTagMapper;
    @Mock private ProfileService profileService;
    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private RedissonClient redissonClient;
    @Mock private com.pulseflow.campaign.analytics.PerformanceSummaryCalculator performanceCalculator;

    private WebQueryService service;

    /**
     * 初始化查询服务依赖替身和固定数据，隔离控制台聚合行为。
     */
    @BeforeEach
    void setUp() {
        service = new WebQueryService(
                campaignMapper, campaignRuleMapper, deliveryTaskMapper,
                clickEventMapper, attributionRecordMapper, userProfileMapper, userEventMapper,
                userTagMapper, profileService, jdbcTemplate,
                redissonClient, performanceCalculator);
    }

    /**
     * 验证 Campaign 列表为业务视图并具有稳定分页元数据。
     */
    @Test
    void listCampaignsReturnsBusinessRowsAndStablePagination() {
        Campaign campaign = Campaign.builder()
                .id(77L)
                .name("召回 Campaign")
                .status("ACTIVE")
                .triggerType("SCHEDULED")
                .channel("IN_APP")
                .createdAt(LocalDateTime.now())
                .build();
        Page<Campaign> result = new Page<>(2, 2);
        result.setRecords(List.of(campaign));
        result.setTotal(5);
        when(campaignMapper.selectPage(any(), any())).thenReturn(result);

        when(performanceCalculator.readCurrent(77L)).thenReturn(
                com.pulseflow.campaign.analytics.CampaignPerformanceSummary.builder()
                        .targetAudienceCount(120L).sentCount(100L).deliveredCount(98L)
                        .clickedCount(12L).convertedCount(3L).unsubscribeCount(0L)
                        .deliveryRate(new BigDecimal("0.98")).clickRate(new BigDecimal("0.1224"))
                        .conversionRate(new BigDecimal("0.2500")).unsubscribeRate(BigDecimal.ZERO).build());

        WebDtos.PageResponse<WebDtos.CampaignListItem> response =
                service.listCampaigns(2, 2, "召回", "ACTIVE", null, null, null, null);

        assertThat(response.page()).isEqualTo(2);
        assertThat(response.pageSize()).isEqualTo(2);
        assertThat(response.total()).isEqualTo(5);
        assertThat(response.totalPages()).isEqualTo(3);
        assertThat(response.items()).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(77L);
            assertThat(item.audience()).isEqualTo(120L);
            assertThat(item.sent()).isEqualTo(100L);
            assertThat(item.delivered()).isEqualTo(98L);
            assertThat(item.clicked()).isEqualTo(12L);
            assertThat(item.converted()).isEqualTo(3L);
            assertThat(item.deliveryRate()).isEqualByComparingTo("0.98");
            assertThat(item.clickRate()).isEqualByComparingTo("0.1224");
            assertThat(item.conversionRate()).isEqualByComparingTo("0.2500");
        });
    }

    /**
     * 验证空列表仍返回统一分页结构和零总页数。
     */
    @Test
    void emptyCampaignPageUsesUnifiedEmptyPageResponse() {
        Page<Campaign> result = new Page<>(1, 10);
        result.setRecords(List.of());
        result.setTotal(0);
        when(campaignMapper.selectPage(any(), any())).thenReturn(result);

        WebDtos.PageResponse<WebDtos.CampaignListItem> response =
                service.listCampaigns(1, 10, null, null, null, null, null, null);

        assertThat(response.items()).isEmpty();
        assertThat(response.total()).isZero();
        assertThat(response.totalPages()).isZero();
    }

    /**
     * 验证不存在的 Campaign ID 抛出资源缺失异常。
     */
    @Test
    void invalidCampaignIdReturnsNotFound() {
        when(campaignMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> service.campaignPerformance(404L, null))
                .isInstanceOf(com.pulseflow.campaign.exception.CampaignResourceNotFoundException.class)
                .hasMessageContaining("404");
    }

    /**
     * 验证 User 360 使用 MySQL 活动事实，并保留统一窗口指标。
     */
    @Test
    void user360UsesEventFactsAndWindowMetrics() {
        UserProfile profile = UserProfile.builder().userId(1024L).nickname("演示用户").status(1).build();
        when(userProfileMapper.selectOne(any())).thenReturn(profile);
        when(profileService.getWindowMetrics(1024L)).thenReturn(Map.of(
                "active_days_7d", new BigDecimal("6"), "order_count_30d", BigDecimal.ONE));
        LocalDateTime lastActive = LocalDateTime.now();
        when(userEventMapper.selectCount(any())).thenReturn(1L);
        when(userEventMapper.selectOne(any())).thenReturn(UserEvent.builder()
                .eventType("CONTENT_VIEW").effectiveEventTime(lastActive).build());
        when(userTagMapper.selectList(any())).thenReturn(List.of(UserTag.builder()
                .tagName("HIGH_VALUE").tagValue("1").calculatedAt(LocalDateTime.now()).build()));
        Page<UserEvent> eventPage = new Page<>(1, 20);
        eventPage.setRecords(List.of());
        eventPage.setTotal(0);
        when(userEventMapper.selectPage(any(), any())).thenReturn(eventPage);

        WebDtos.UserDetail detail = service.userDetail(1024L, 1, 20);

        assertThat(detail.lastActiveAt()).isEqualTo(lastActive);
        assertThat(detail.todayViews()).isEqualTo(1);
        assertThat(detail.windowMetrics()).containsEntry("activeDays7d", new BigDecimal("6"))
                .containsEntry("orderCount30d", BigDecimal.ONE);
        assertThat(detail.tags()).containsExactly("HIGH_VALUE");
    }

    /**
     * 验证总览的发送成功率以今日发送尝试为分母，并区分点击/归因去重人数与归因记录数。
     */
    @Test
    void dashboardUsesAttemptsAsDeliveryDenominatorAndSeparatesRecordsFromUsers() {
        when(campaignMapper.selectCount(any())).thenReturn(2L);
        when(jdbcTemplate.queryForObject(any(String.class), eq(Number.class), any(Object[].class)))
                .thenAnswer(invocation -> {
                    String sql = invocation.getArgument(0);
                    if (sql.contains("event_type IN")) return 50L;
                    if (sql.contains("FROM user_event WHERE")) return 1000L;
                    if (sql.contains("status = 'SENT'")) {
                        assertThat(sql).contains("sent_at IS NOT NULL", "first_send_attempt_at >= ? AND first_send_attempt_at < ?");
                        return 170L;
                    }
                    if (sql.contains("first_send_attempt_at")) return 200L;
                    if (sql.contains("DISTINCT c.user_id")) return 40L;
                    if (sql.contains("DISTINCT a.user_id")) return 6L;
                    return 8L;
                });

        WebDtos.DashboardSummary summary = service.dashboardSummary();

        assertThat(summary.todayEvents()).isEqualTo(1000L);
        assertThat(summary.activeUsers()).isEqualTo(50L);
        assertThat(summary.todayDeliveries()).isEqualTo(170L);
        assertThat(summary.deliverySuccessRate()).isEqualByComparingTo("0.8500");
        assertThat(summary.todayClicks()).isEqualTo(40L);
        assertThat(summary.todayConversions()).isEqualTo(6L);
        assertThat(summary.todayAttributions()).isEqualTo(8L);
    }

    /**
     * 验证按操作员范围读取活动时隐藏他人活动，审批人（无范围限制）可见。
     */
    @Test
    void campaignReadsAreScopedToOwnerUnlessReviewer() {
        Campaign other = Campaign.builder().id(404L).name("他人活动").status("ACTIVE")
                .triggerType("SCHEDULED").channel("IN_APP").createdBy(9999L)
                .createdAt(LocalDateTime.now()).build();
        when(campaignMapper.selectById(404L)).thenReturn(other);
        when(performanceCalculator.readCurrent(404L)).thenReturn(
                com.pulseflow.campaign.analytics.CampaignPerformanceSummary.builder()
                        .campaignId(404L).sentCount(0L).deliveredCount(0L).clickedCount(0L)
                        .convertedCount(0L).unsubscribeCount(0L).calculatedAt(LocalDateTime.now()).build());

        assertThatThrownBy(() -> service.campaignPerformance(404L, 1024L))
                .isInstanceOf(com.pulseflow.campaign.exception.CampaignResourceNotFoundException.class);
        assertThat(service.campaignPerformance(404L, null).campaignId()).isEqualTo(404L);
        assertThat(service.campaignPerformance(404L, 9999L).campaignId()).isEqualTo(404L);
    }
}
