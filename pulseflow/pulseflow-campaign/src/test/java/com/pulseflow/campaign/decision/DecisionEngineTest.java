package com.pulseflow.campaign.decision;

import com.pulseflow.campaign.config.CampaignConfig;
import com.pulseflow.campaign.config.CampaignConfigMetrics;
import com.pulseflow.campaign.config.CampaignConfigProperties;
import com.pulseflow.campaign.config.CampaignConfigService;
import com.pulseflow.campaign.delay.DelayedTaskManager;
import com.pulseflow.campaign.delivery.DeliveryService;
import com.pulseflow.common.dto.DeliveryTaskDto;
import com.pulseflow.common.enums.CampaignStatus;
import com.pulseflow.common.enums.TriggerType;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.mapper.UserEventMapper;
import com.pulseflow.profile.service.ProfileService;
import com.pulseflow.profile.service.ProfileService.WindowMetricsUnavailableException;
import com.pulseflow.profile.service.UserPreferenceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DecisionEngineTest {

    private CampaignConfigService campaignConfigs;
    private ProfileService profileService;
    private DeliveryService deliveryService;
    private DelayedTaskManager delayedTaskManager;
    private UserPreferenceService userPreferenceService;
    private DecisionEngine decisionEngine;

    /**
     * 初始化活动、画像、触达与延迟调度依赖替身。
     */
    @BeforeEach
    void setUp() {
        campaignConfigs = mock(CampaignConfigService.class);
        profileService = mock(ProfileService.class);
        deliveryService = mock(DeliveryService.class);
        delayedTaskManager = mock(DelayedTaskManager.class);
        userPreferenceService = mock(UserPreferenceService.class);
        var properties = new CampaignConfigProperties(CampaignConfigProperties.Mode.ORIGINAL,
                100, Duration.ofSeconds(5), Duration.ofSeconds(30));
        var metrics = new CampaignConfigMetrics(new SimpleMeterRegistry(), properties);
        var transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        when(campaignConfigs.usesOriginalQueries()).thenReturn(true);
        decisionEngine = new DecisionEngine(campaignConfigs, profileService, deliveryService, delayedTaskManager,
                userPreferenceService, mock(UserEventMapper.class), metrics, transactions);

        // Default: user passes pre-filter (DND / unsub / converted).
        when(userPreferenceService.canDeliver(anyLong(), anyLong(), anyString())).thenReturn(true);
    }

    // ---------- helpers ----------

    /** Build an ACTIVE EVENT-trigger campaign active right now. */
    private Campaign eventCampaign(Long id, String eventTypes) {
        return Campaign.builder()
                .id(id)
                .name("event-campaign-" + id)
                .status(CampaignStatus.ACTIVE.name())
                .triggerType(TriggerType.EVENT.name())
                .eventTypes(eventTypes)
                .channel("IN_APP")
                .messageTemplate("hello-user")
                .startTime(LocalDateTime.now().minusHours(1))
                .endTime(LocalDateTime.now().plusHours(1))
                .build();
    }

    /** Build an ACTIVE DELAYED-trigger campaign (e.g. cart-abandon recall). */
    private Campaign delayedCampaign(Long id, String eventTypes, int delaySeconds) {
        return Campaign.builder()
                .id(id)
                .name("delayed-campaign-" + id)
                .status(CampaignStatus.ACTIVE.name())
                .triggerType(TriggerType.DELAYED.name())
                .eventTypes(eventTypes)
                .channel("IN_APP")
                .messageTemplate("cart-recall")
                .delaySeconds(delaySeconds)
                .startTime(LocalDateTime.now().minusHours(1))
                .endTime(LocalDateTime.now().plusHours(1))
                .build();
    }

    /**
     * 构造带类型和 JSON 配置的活动规则。
     */
    private CampaignRule rule(Long campaignId, String type, String configJson) {
        return CampaignRule.builder()
                .id(1L)
                .campaignId(campaignId)
                .ruleName("rule-" + type)
                .ruleType(type)
                .ruleConfig(configJson)
                .priority(0)
                .enabled(1)
                .build();
    }

    private void eventConfig(Campaign campaign, CampaignRule rule) {
        var config = new CampaignConfig(campaign, List.of());
        when(campaignConfigs.eventCandidates(campaign.getEventTypes())).thenReturn(List.of(config));
        when(campaignConfigs.eventRules(config)).thenReturn(List.of(rule));
    }

    /**
     * 构造具有用户、事件类型和业务属性的标准决策上下文。
     */
    private Map<String, Object> eventMap(String eventId, Long userId, String eventType,
                                          Map<String, Object> properties) {
        Map<String, Object> map = new HashMap<>();
        map.put("eventId", eventId);
        map.put("userId", userId);
        map.put("eventType", eventType);
        map.put("properties", properties);
        return map;
    }

    // ---------- tests ----------

    /**
     * 验证画像标签命中后进入触达任务创建链路。
     */
    @Test
    @DisplayName("PROFILE tag EQ rule matches → creates DeliveryTask")
    void profileTagRuleMatches() {
        Campaign campaign = eventCampaign(100L, "CONTENT_VIEW");
        eventConfig(campaign, rule(100L, "PROFILE",
                "{\"tagName\":\"HIGH_VALUE\",\"operator\":\"EQ\",\"value\":\"1\"}"));
        when(profileService.hasTag(1001L, "HIGH_VALUE")).thenReturn(true);

        decisionEngine.evaluate(eventMap("evt-1", 1001L, "CONTENT_VIEW", Map.of()));

        verify(deliveryService).insertPendingEventTask(any(DeliveryTaskDto.class));
        verify(campaignConfigs, never()).delayedCandidates(anyString());
    }

    @Test
    void eventWindowRuleCannotMatchOrReadMetrics() {
        Campaign campaign = eventCampaign(101L, "CONTENT_VIEW");
        eventConfig(campaign, rule(101L, "PROFILE",
                "{\"metricType\":\"activeDays7d\",\"operator\":\"GTE\",\"threshold\":5}"));
        decisionEngine.evaluate(eventMap("evt-2", 1001L, "CONTENT_VIEW", Map.of()));

        verifyNoInteractions(profileService, deliveryService);
    }

    /**
     * 验证事件属性条件正确匹配。
     */
    @Test
    @DisplayName("EVENT property equals rule matches → creates DeliveryTask")
    void eventPropertyRuleMatches() {
        Campaign campaign = eventCampaign(102L, "ADD_CART");
        eventConfig(campaign, rule(102L, "EVENT",
                "{\"propertyKey\":\"category\",\"propertyValue\":\"electronics\"}"));

        decisionEngine.evaluate(eventMap("evt-3", 1001L, "ADD_CART",
                Map.of("category", "electronics")));

        verify(deliveryService).insertPendingEventTask(any(DeliveryTaskDto.class));
    }

    @Test
    void eventFrequencyMetricFailsClosedEvenForALowThreshold() {
        Campaign campaign = eventCampaign(103L, "CONTENT_VIEW");
        eventConfig(campaign, rule(103L, "FREQUENCY",
                "{\"metricType\":\"sendCount24h\",\"operator\":\"LT\",\"threshold\":3}"));
        decisionEngine.evaluate(eventMap("evt-4", 1001L, "CONTENT_VIEW", Map.of()));

        verifyNoInteractions(profileService, deliveryService);
    }

    @Test
    void enginePropagatesDependencyFailures() {
        Campaign campaign = eventCampaign(104L, "CONTENT_VIEW");
        eventConfig(campaign, rule(104L, "PROFILE",
                "{\"tagName\":\"HIGH_VALUE\",\"operator\":\"EQ\",\"value\":\"1\"}"));
        when(profileService.hasTag(1001L, "HIGH_VALUE")).thenReturn(true);
        var failure = new IllegalArgumentException("dependency configuration failed");
        when(deliveryService.insertPendingEventTask(any())).thenThrow(failure);
        assertThatThrownBy(() -> decisionEngine.evaluate(eventMap("evt-5", 1001L, "CONTENT_VIEW", Map.of())))
                .isSameAs(failure);
    }

    @Test
    void scheduledRulesUseDecimalWindowsAndDeferUnavailablePages() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> candidates = List.of(1001L, 1002L);
        when(profileService.requireWindowMetrics(candidates, now)).thenReturn(Map.of(
                1001L, Map.of(BehaviorWindow.ACTIVE_DAYS, BigDecimal.valueOf(6),
                        BehaviorWindow.ORDER_COUNT, BigDecimal.ZERO, BehaviorWindow.SPEND, new BigDecimal("120.01")),
                1002L, Map.of(BehaviorWindow.ACTIVE_DAYS, BigDecimal.ZERO,
                        BehaviorWindow.ORDER_COUNT, BigDecimal.ZERO, BehaviorWindow.SPEND, BigDecimal.ZERO)));

        CampaignRule supported = rule(104L, "PROFILE",
                "{\"metricType\":\"spend30d\",\"operator\":\"GT\",\"threshold\":120.00}");
        CampaignRule retired = rule(104L, "FREQUENCY",
                "{\"metricType\":\"search_1h\",\"operator\":\"EQ\",\"threshold\":0}");
        assertThat(decisionEngine.matchScheduledAudience(candidates, List.of(supported), now)).containsExactly(1001L);
        assertThat(decisionEngine.matchScheduledAudience(candidates, List.of(retired), now)).isEmpty();
        when(profileService.requireWindowMetrics(candidates, now)).thenThrow(new WindowMetricsUnavailableException());
        assertThatThrownBy(() -> decisionEngine.matchScheduledAudience(candidates, List.of(supported), now))
                .isInstanceOf(WindowMetricsUnavailableException.class);
    }

    /**
     * 验证延迟任务标识包含购物车条目并正确调度。
     */
    @Test
    @DisplayName("DELAYED campaign with cartItemId → schedules delayed task")
    void delayedTaskScheduledWithCartItemId() {
        Campaign campaign = delayedCampaign(200L, "ADD_CART", 1800);
        when(campaignConfigs.delayedCandidates("ADD_CART")).thenReturn(List.of(new CampaignConfig(campaign, List.of())));

        decisionEngine.evaluate(eventMap("evt-6", 1001L, "ADD_CART",
                Map.of("cartItemId", "SKU-123")));

        // taskId = campaignId:userId:cartItemId:eventId = "200:1001:SKU-123:evt-6"
        verify(delayedTaskManager).addDelayedTask(
                eq("DELAYED_CAMPAIGN"),
                eq("200:1001:SKU-123:evt-6"),
                anyLong());
        verify(deliveryService, never()).insertPendingEventTask(any());
    }

    @Test
    void malformedKnownRuleDoesNotBecomeAnUnconditionalMatch() {
        Campaign campaign = eventCampaign(101L, "CONTENT_VIEW");
        eventConfig(campaign, rule(101L, "EVENT", "{\"propertyKey\":99,\"propertyValue\":\"shoes\"}"));
        decisionEngine.evaluate(eventMap("evt-invalid-rule", 1001L, "CONTENT_VIEW", Map.of()));
        verify(deliveryService, never()).insertPendingEventTask(any(DeliveryTaskDto.class));
    }

}
