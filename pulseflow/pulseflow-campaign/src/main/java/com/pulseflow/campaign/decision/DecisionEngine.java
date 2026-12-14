package com.pulseflow.campaign.decision;

import com.pulseflow.campaign.config.CampaignConfig;
import com.pulseflow.campaign.config.CampaignConfigMetrics;
import com.pulseflow.campaign.config.CampaignConfigService;
import com.pulseflow.campaign.delay.DelayedTaskManager;
import com.pulseflow.campaign.delivery.DeliveryService;
import com.pulseflow.common.dto.DeliveryTaskDto;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.common.util.CartEvent;
import com.pulseflow.common.util.DedupKeyUtil;
import com.pulseflow.common.util.DelayedTaskConstants;
import com.pulseflow.common.util.JsonUtil;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignExecution;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.entity.DeliveryTask;
import com.pulseflow.mapper.UserEventMapper;
import com.pulseflow.profile.service.ProfileService;
import com.pulseflow.profile.service.UserPreferenceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Slf4j
@Service
@RequiredArgsConstructor
public class DecisionEngine {

    private final CampaignConfigService campaignConfigs;
    private final ProfileService profileService;
    private final DeliveryService deliveryService;
    private final DelayedTaskManager delayedTaskManager;
    private final UserPreferenceService userPreferenceService;
    private final UserEventMapper userEventMapper;
    private final CampaignConfigMetrics configMetrics;
    private final PlatformTransactionManager transactions;

    /** Delayed task type used for the Redis ZSET namespace. */
    private static final String DELAYED_TASK_TYPE = DelayedTaskConstants.CAMPAIGN_TASK_TYPE;

    /**
     * Evaluate an event against matching active campaigns.
     * Handles both EVENT (immediate) and DELAYED (scheduled) trigger types.
     * Called outside a transaction. Exceptions reach the caller's compensation logic.
     *
     * <p><b>异常传播契约</b>：业务跳过（规则不匹配、预过滤不通过、dedup 命中）
     * 在内部处理，基础设施异常向外传播以触发补偿。</p>
     */
    public void evaluate(Map<String, Object> eventMap) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("Event decision must start outside a transaction");
        }
        List<DeliveryTask> committed = configMetrics.recordDecision(() -> decideInTransaction(eventMap));
        if (!committed.isEmpty()) deliveryService.publishCommittedTasks(committed);
    }

    private List<DeliveryTask> decideInTransaction(Map<String, Object> eventMap) {
        String eventType = (String) eventMap.get("eventType");
        Long userId = toLong(eventMap.get("userId"));
        String eventId = (String) eventMap.get("eventId");
        TransactionTemplate decision = new TransactionTemplate(transactions);
        if (campaignConfigs.usesOriginalQueries()) {
            return decision.execute(status -> evaluateEvent(eventMap, userId, eventId,
                    campaignConfigs.eventCandidates(eventType), () -> delayedCandidates(eventType)));
        }

        List<CampaignConfig> immediate = campaignConfigs.eventCandidates(eventType);
        List<CampaignConfig> delayed = delayedCandidates(eventType);
        return decision.execute(status -> evaluateEvent(eventMap, userId, eventId, immediate, () -> delayed));
    }

    private List<CampaignConfig> delayedCandidates(String eventType) {
        return "ADD_CART".equals(eventType) ? campaignConfigs.delayedCandidates(eventType) : List.of();
    }

    private List<DeliveryTask> evaluateEvent(Map<String, Object> eventMap, Long userId, String eventId,
                                             List<CampaignConfig> immediate, Supplier<List<CampaignConfig>> delayed) {
        List<DeliveryTask> inserted = new ArrayList<>();
        // ---- EVENT (immediate) campaigns ----
        for (CampaignConfig config : immediate) {
            Campaign campaign = config.campaign();
            if (!inActiveWindow(campaign)
                    || !allRulesMatched(campaignConfigs.eventRules(config), userId, eventMap, null)
                    || !userPreferenceService.canDeliver(userId, campaign.getId(), campaign.getChannel())) {
                continue;
            }
            DeliveryTaskDto dto = DeliveryTaskDto.builder()
                    .campaignId(campaign.getId()).userId(userId)
                    .dedupKey(DedupKeyUtil.forEvent(campaign.getId(), userId, eventId))
                    .triggerEventId(eventId).channel(campaign.getChannel())
                    .messageContent(campaign.getMessageTemplate()).createdAt(LocalDateTime.now())
                    .build();
            DeliveryTask task = deliveryService.insertPendingEventTask(dto);
            if (task != null) inserted.add(task);
            log.info("EVENT rule matched: campaign={}, userId={}, eventId={}",
                    campaign.getId(), userId, eventId);
        }

        // ---- DELAYED campaigns (cart abandon) ----
        // Schedule a delayed task; actual delivery happens after delay_seconds
        // when DelayedTaskExecutor checks the condition (item still in cart).
        for (CampaignConfig config : delayed.get()) {
            Campaign campaign = config.campaign();
            if (!inActiveWindow(campaign)) continue;

            String cartItemId = CartEvent.itemId(getProperties(eventMap));
            if (cartItemId == null) {
                log.warn("DELAYED campaign {} matched event {} but no cartItemId in properties",
                        campaign.getId(), eventId);
                continue;
            }

            int delaySeconds = campaign.getDelaySeconds() != null ? campaign.getDelaySeconds() : 0;
            if (delaySeconds <= 0) {
                log.warn("DELAYED campaign {} has non-positive delay_seconds", campaign.getId());
                continue;
            }

            String taskId = DedupKeyUtil.forDelayed(campaign.getId(), userId, cartItemId, eventId);
            String time = (String) eventMap.get("effectiveEventTime");
            LocalDateTime addedAt = time == null ? LocalDateTime.now() : LocalDateTime.parse(time.replace(' ', 'T'));
            long executeAtMillis = addedAt.plusSeconds(delaySeconds)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            delayedTaskManager.addDelayedTask(DELAYED_TASK_TYPE, taskId, executeAtMillis);
            log.info("DELAYED task scheduled: campaign={}, userId={}, cartItemId={}, executeAt={}",
                    campaign.getId(), userId, cartItemId, executeAtMillis);
        }
        return inserted;
    }

    /** Select a page outside a transaction, then fence its short write against the current lease. */
    public boolean evaluateBatch(Campaign campaign, List<Long> userIds,
                                 CampaignExecution attempt, BehaviorWindow window) {
        LocalDateTime now = LocalDateTime.now();
        if (!window.today().equals(now.toLocalDate())) {
            throw new IllegalStateException("Calendar date changed while selecting the audience");
        }
        List<Long> candidates = inActiveWindow(campaign)
                ? matchWindowAudience(userIds, campaignConfigs.scheduledRules(campaign.getId()), now) : List.of();
        List<Long> eligible = userPreferenceService.deliverableUsers(candidates, campaign.getId(), campaign.getChannel());
        return deliveryService.createScheduledPage(campaign, attempt, eligible, window);
    }

    /** Audience preview and execution share the window predicate and payment fact lookup. */
    public List<Long> matchScheduledAudience(List<Long> userIds, List<CampaignRule> rules, LocalDateTime now) {
        return withoutRecentPayments(matchWindowAudience(userIds, rules, now), new BehaviorWindow(now.toLocalDate()));
    }

    private List<Long> matchWindowAudience(List<Long> userIds, List<CampaignRule> rules, LocalDateTime now) {
        Map<Long, Map<String, BigDecimal>> snapshots = profileService.requireWindowMetrics(userIds, now);
        return userIds.stream().filter(userId -> {
            Map<String, BigDecimal> metrics = snapshots.get(userId);
            return metrics.get(BehaviorWindow.ACTIVE_DAYS)
                            .compareTo(BigDecimal.valueOf(2)) >= 0
                    && metrics.get(BehaviorWindow.ORDER_COUNT).signum() == 0
                    && allRulesMatched(rules, userId, Map.of(), metrics);
        }).toList();
    }

    private List<Long> withoutRecentPayments(List<Long> userIds, BehaviorWindow window) {
        if (userIds.isEmpty()) return userIds;
        var paid = new HashSet<>(userEventMapper.selectPaidUsers(
                userIds, window.purchaseStart(), window.endExclusive()));
        return userIds.stream().filter(id -> !paid.contains(id)).toList();
    }

    // ---------- rule evaluation ----------

    /**
     * 逐条执行规则并在首个失败处短路；空规则列表按全部匹配处理。
     */
    private boolean allRulesMatched(List<CampaignRule> rules, Long userId, Map<String, Object> eventMap,
                                    Map<String, BigDecimal> windowMetrics) {
        for (CampaignRule rule : rules) {
            if (!evaluateRule(rule, userId, eventMap, windowMetrics)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 检查当前本地时间是否位于 Campaign 起止窗口内；未配置的边界不限制，恰好等于边界时允许。
     */
    private boolean inActiveWindow(Campaign campaign) {
        LocalDateTime now = LocalDateTime.now();
        if (campaign.getStartTime() != null && now.isBefore(campaign.getStartTime())) return false;
        if (campaign.getEndTime() != null && now.isAfter(campaign.getEndTime())) return false;
        return true;
    }

    /** Treat malformed stored rules as non-matches and let storage failures reach recovery. */
    private boolean evaluateRule(CampaignRule rule, Long userId, Map<String, Object> eventMap,
                                 Map<String, BigDecimal> windowMetrics) {
        Map<String, Object> config;
        try {
            config = JsonUtil.fromJson(rule.getRuleConfig(), Map.class);
        } catch (RuntimeException e) {
            log.warn("Cannot parse rule {} ({})", rule.getId(), e.getClass().getSimpleName());
            return false;
        }
        if (config == null) return false;
        String ruleType = rule.getRuleType();
        String operator = String.valueOf(config.get("operator"));
        if ("PROFILE".equals(ruleType) && config.get("tagName") != null && !config.containsKey("metricType")) {
            if (!(config.get("tagName") instanceof String tagName) || tagName.isBlank()) return false;
            String value = String.valueOf(config.get("value"));
            if ("EQ".equals(operator) && !"1".equals(value) && !"0".equals(value)) return false;
            boolean hasTag = profileService.hasTag(userId, tagName);
            return "EQ".equals(operator) ? hasTag == "1".equals(value) : hasTag;
        }
        if (("PROFILE".equals(ruleType) || "FREQUENCY".equals(ruleType))
                && config.get("metricType") instanceof String metricType) {
            String type = BehaviorWindow.ruleMetricType(metricType);
            if (windowMetrics == null || config.containsKey("tagName") || !BehaviorWindow.METRIC_TYPES.contains(type)) {
                log.debug("Unsupported metric {} for rule {}", metricType, rule.getId());
                return false;
            }
            BigDecimal threshold;
            try {
                threshold = new BigDecimal(String.valueOf(config.get("threshold")));
            } catch (NumberFormatException e) {
                log.warn("Invalid metric threshold for rule {}", rule.getId());
                return false;
            }
            return compare(windowMetrics.get(type), operator, threshold);
        }
        if ("EVENT".equals(ruleType)) {
            return windowMetrics == null && config.get("propertyKey") instanceof String propKey && !propKey.isBlank()
                    && config.containsKey("propertyValue")
                    && String.valueOf(config.get("propertyValue"))
                    .equals(String.valueOf(getProperties(eventMap).get(propKey)));
        }
        return false;
    }

    private boolean compare(BigDecimal left, String operator, BigDecimal right) {
        if (left == null) return false;
        int result = left.compareTo(right);
        return switch (operator) {
            case "GT" -> result > 0;
            case "LT" -> result < 0;
            case "GTE" -> result >= 0;
            case "LTE" -> result <= 0;
            case "EQ" -> result == 0;
            case "NE" -> result != 0;
            default -> false;
        };
    }

    /**
     * 从事件上下文提取 properties 映射；缺失或类型不符时返回空映射。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> getProperties(Map<String, Object> eventMap) {
        Object props = eventMap.get("properties");
        if (props instanceof Map) return (Map<String, Object>) props;
        return Collections.emptyMap();
    }

    /**
     * 将数值或整数字符串转换为 Long，null 返回零；非法文本继续抛出解析异常。
     */
    private Long toLong(Object val) {
        if (val == null) return 0L;
        if (val instanceof Number) return ((Number) val).longValue();
        return Long.parseLong(String.valueOf(val));
    }
}
