package com.pulseflow.boot.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.campaign.draft.CampaignDraft;
import com.pulseflow.campaign.analytics.PerformanceSummaryCalculator;
import com.pulseflow.campaign.analytics.CampaignPerformanceSummary;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.common.util.JsonUtil;
import com.pulseflow.entity.AttributionRecord;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.entity.ClickEvent;
import com.pulseflow.entity.DeliveryTask;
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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Aggregates business-facing read models for the web console.
 *
 * <p>Write paths remain in their existing domain services. This service only
 * composes existing mappers and the authoritative performance tables, so the
 * browser never receives a mapper-shaped CRUD contract.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebQueryService {

    private static final DateTimeFormatter HOUR_LABEL = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY_LABEL = DateTimeFormatter.ofPattern("MM-dd");

    private final CampaignMapper campaignMapper;
    private final CampaignRuleMapper campaignRuleMapper;
    private final DeliveryTaskMapper deliveryTaskMapper;
    private final ClickEventMapper clickEventMapper;
    private final AttributionRecordMapper attributionRecordMapper;
    private final UserProfileMapper userProfileMapper;
    private final UserEventMapper userEventMapper;
    private final UserTagMapper userTagMapper;
    private final ProfileService profileService;
    private final JdbcTemplate jdbcTemplate;
    private final RedissonClient redissonClient;
    private final PerformanceSummaryCalculator performanceCalculator;

    /**
     * 按本地当日零点统计事件、去重活跃用户、发送、点击和归因记录，并统计 ACTIVE Campaign 数。
     */
    public WebDtos.DashboardSummary dashboardSummary() {
        LocalDateTime start = LocalDate.now().atStartOfDay();
        LocalDateTime end = start.plusDays(1);
        long todayEvents = count("SELECT COUNT(*) FROM user_event WHERE effective_event_time >= ? AND effective_event_time < ?", start, end);
        long activeUsers = count("SELECT COUNT(DISTINCT user_id) FROM user_event "
                + "WHERE effective_event_time >= ? AND effective_event_time < ? "
                + "AND event_type IN ('CONTENT_VIEW','ADD_CART')", start, end);
        long runningCampaigns = campaignMapper.selectCount(
                new LambdaQueryWrapper<Campaign>().eq(Campaign::getStatus, "ACTIVE"));
        long todayAttempts = count("SELECT COUNT(*) FROM delivery_task "
                + "WHERE first_send_attempt_at >= ? AND first_send_attempt_at < ?", start, end);
        long todayDelivered = count("SELECT COUNT(*) FROM delivery_task "
                + "WHERE status = 'SENT' AND sent_at IS NOT NULL "
                + "AND first_send_attempt_at >= ? AND first_send_attempt_at < ?", start, end);
        long todayClicks = count("SELECT COUNT(DISTINCT c.user_id)" + ClickEventMapper.VALID_FROM
                + "WHERE" + ClickEventMapper.VALID_WHERE + "AND c.click_time >= ? AND c.click_time < ?", start, end);
        long todayConversions = count("SELECT COUNT(DISTINCT a.user_id)" + AttributionRecordMapper.VALID_FROM
                + "WHERE" + ClickEventMapper.VALID_WHERE + "AND a.credited_at >= ? AND a.credited_at < ?", start, end);
        long todayAttributions = count("SELECT COUNT(*)" + AttributionRecordMapper.VALID_FROM
                + "WHERE" + ClickEventMapper.VALID_WHERE + "AND a.credited_at >= ? AND a.credited_at < ?", start, end);

        return new WebDtos.DashboardSummary(
                todayEvents,
                activeUsers,
                runningCampaigns,
                todayDelivered,
                todayAttempts,
                PerformanceSummaryCalculator.rate(todayDelivered, todayAttempts),
                todayClicks,
                todayConversions,
                todayAttributions);
    }

    /**
     * 输出最近二十四小时事件趋势和一至三十天的触达、转化日趋势，缺失时间桶补零。
     */
    public WebDtos.DashboardTrends dashboardTrends(int days) {
        int safeDays = Math.min(Math.max(days, 1), 30);
        LocalDateTime hourStart = LocalDateTime.now().withMinute(0).withSecond(0).withNano(0).minusHours(23);
        LocalDate dayStart = LocalDate.now().minusDays(safeDays - 1L);

        List<WebDtos.TrendPoint> events = hourlyTrend(
                "SELECT DATE_FORMAT(effective_event_time, '%Y-%m-%d %H:00:00') AS bucket, COUNT(*) AS value "
                        + "FROM user_event WHERE effective_event_time >= ? GROUP BY bucket ORDER BY bucket",
                hourStart,
                24);
        List<WebDtos.TrendPoint> deliveries = dailyTrend(
                "SELECT DATE_FORMAT(first_send_attempt_at, '%Y-%m-%d') AS bucket, COUNT(*) AS value "
                        + "FROM delivery_task WHERE status = 'SENT' AND sent_at IS NOT NULL "
                        + "AND first_send_attempt_at >= ? GROUP BY bucket ORDER BY bucket",
                dayStart.atStartOfDay(),
                safeDays);
        List<WebDtos.TrendPoint> conversions = dailyTrend(
                "SELECT DATE_FORMAT(a.credited_at, '%Y-%m-%d') AS bucket, COUNT(*) AS value "
                        + AttributionRecordMapper.VALID_FROM + "WHERE" + ClickEventMapper.VALID_WHERE
                        + "AND a.credited_at >= ? GROUP BY bucket ORDER BY bucket",
                dayStart.atStartOfDay(),
                safeDays);
        return new WebDtos.DashboardTrends(events, deliveries, conversions);
    }

    /**
     * 规范分页参数后按名称、状态、创建者和创建时间筛选 Campaign，并补充每个活动的绩效计数。
     */
    public WebDtos.PageResponse<WebDtos.CampaignListItem> listCampaigns(
            int page, int pageSize, String keyword, String status,
            Long createdBy, String startTime, String endTime, Long ownerFilter) {
        int safePage = safePage(page);
        int safeSize = safePageSize(pageSize);
        LocalDateTime from = parseDateTime(startTime);
        LocalDateTime to = parseDateTime(endTime);
        IPage<Campaign> result = campaignMapper.selectPage(
                new Page<>(safePage, safeSize),
                new LambdaQueryWrapper<Campaign>()
                        .like(hasText(keyword), Campaign::getName, trim(keyword))
                        .eq(hasText(status), Campaign::getStatus, trim(status))
                        .eq(ownerFilter != null, Campaign::getCreatedBy, ownerFilter)
                        .eq(createdBy != null, Campaign::getCreatedBy, createdBy)
                        .ge(from != null, Campaign::getCreatedAt, from)
                        .le(to != null, Campaign::getCreatedAt, to)
                        .orderByDesc(Campaign::getCreatedAt));

        Map<Long, WebDtos.CampaignProgress> progress = campaignProgress(result.getRecords());
        List<WebDtos.CampaignListItem> items = result.getRecords().stream()
                .map(campaign -> {
                    PerformanceNumbers p = performanceNumbers(campaign.getId());
                    return new WebDtos.CampaignListItem(
                            campaign.getId(), campaign.getName(), campaign.getStatus(),
                            campaign.getTriggerType(), campaign.getChannel(), p.audience(),
                            p.sent(), p.delivered(), p.clicked(), p.converted(),
                            p.deliveryRate(), p.clickRate(), p.conversionRate(),
                            campaign.getCreatedAt(), campaign.getCreatedBy(), campaign.getStartTime(),
                            campaign.getEndTime(), campaign.getApprovalStatus(), progress.get(campaign.getId()));
                })
                .toList();
        return page(items, result.getTotal(), safePage, safeSize);
    }

    /**
     * 加载 Campaign、按优先级排列的规则和绩效摘要，组合人群与归因展示信息；当前实现不使用 operatorId 过滤。
     */
    public WebDtos.CampaignDetail campaignDetail(Long campaignId, Long ownerFilter) {
        Campaign campaign = findCampaignScoped(campaignId, ownerFilter);
        List<WebDtos.RuleView> rules = campaignRuleMapper.selectList(
                        new LambdaQueryWrapper<CampaignRule>()
                                .eq(CampaignRule::getCampaignId, campaignId)
                                .orderByAsc(CampaignRule::getPriority, CampaignRule::getId))
                .stream()
                .map(this::toRuleView)
                .toList();
        PerformanceNumbers p = performanceNumbers(campaignId);
        CampaignDraft source = draftSource(campaign);
        WebDtos.AudienceView audience = new WebDtos.AudienceView(
                source == null ? null : source.getEstimatedAudienceCount(),
                source == null ? null : source.getProfileDataVersion(),
                source == null ? null : source.getPreviewAt(),
                source == null || source.getEstimatedAudienceCount() == null ? "UNKNOWN" : "ESTIMATE",
                List.of());
        WebDtos.DeliverySummary deliverySummary = p.toDeliverySummary();
        WebDtos.AttributionSummary attributionSummary = new WebDtos.AttributionSummary(
                p.converted(), p.attributedRecords(), "CLICK_LAST_TOUCH", 24);
        return new WebDtos.CampaignDetail(
                toCampaignView(campaign), rules, audience, deliverySummary, attributionSummary);
    }

    /**
     * 先确认 Campaign 存在，再将预计算或降级统计转换为绩效视图。
     */
    public WebDtos.PerformanceView campaignPerformance(Long campaignId, Long ownerFilter) {
        Campaign campaign = findCampaignScoped(campaignId, ownerFilter);
        return performanceNumbers(campaignId).toView(campaign, draftSource(campaign));
    }

    /**
     * 查询指定 Campaign 一至三十天内成功发送的日计数；缺失日期或统计查询失败时相应时间桶为零。
     */
    public List<WebDtos.TrendPoint> campaignDeliveryTrend(Long campaignId, Long ownerFilter, int days) {
        findCampaignScoped(campaignId, ownerFilter);
        int safeDays = Math.min(Math.max(days, 1), 30);
        LocalDate start = LocalDate.now().minusDays(safeDays - 1L);
        Map<String, Long> values;
        try {
            values = jdbcTemplate.queryForList(
                    "SELECT DATE_FORMAT(sent_at, '%Y-%m-%d') AS bucket, COUNT(*) AS value "
                            + "FROM delivery_task WHERE campaign_id = ? AND status = 'SENT' "
                            + "AND sent_at >= ? GROUP BY bucket ORDER BY bucket",
                    campaignId, start.atStartOfDay()).stream().collect(Collectors.toMap(
                    row -> string(row.get("bucket")),
                    row -> number(row.get("value")),
                    Long::sum,
                    LinkedHashMap::new));
        } catch (DataAccessException e) {
            values = Collections.emptyMap();
        }
        List<WebDtos.TrendPoint> output = new ArrayList<>();
        for (int i = 0; i < safeDays; i++) {
            LocalDate bucket = start.plusDays(i);
            output.add(new WebDtos.TrendPoint(bucket.format(DAY_LABEL), values.getOrDefault(bucket.toString(), 0L)));
        }
        return output;
    }

    /**
     * 确认 Campaign 存在后复用触达分页查询，将结果限制在该 Campaign 下。
     */
    public WebDtos.PageResponse<WebDtos.DeliveryListItem> campaignDeliveries(
            Long campaignId, Long ownerFilter, int page, int pageSize, String userId, String channel, String status) {
        findCampaignScoped(campaignId, ownerFilter);
        return listDeliveries(campaignId, page, pageSize, userId, channel, status, null, null);
    }

    /**
     * 确认 Campaign 存在后复用归因分页查询。
     */
    public WebDtos.PageResponse<WebDtos.AttributionView> campaignAttributions(
            Long campaignId, Long ownerFilter, int page, int pageSize) {
        findCampaignScoped(campaignId, ownerFilter);
        return listAttributions(campaignId, page, pageSize, null, null, null);
    }

    /**
     * 按昵称或用户 ID 关键词及状态分页查询画像，为每项补充窗口指标、最近活跃时间和标签。
     */
    public WebDtos.PageResponse<WebDtos.UserListItem> listUsers(
            int page, int pageSize, String keyword, Integer status) {
        int safePage = safePage(page);
        int safeSize = safePageSize(pageSize);
        IPage<UserProfile> result = userProfileMapper.selectPage(
                new Page<>(safePage, safeSize),
                new LambdaQueryWrapper<UserProfile>()
                        .and(hasText(keyword), wrapper -> wrapper
                                .like(UserProfile::getNickname, trim(keyword))
                                .or()
                                .like(UserProfile::getUserId, trim(keyword)))
                        .eq(status != null, UserProfile::getStatus, status)
                        .orderByDesc(UserProfile::getUpdatedAt));
        List<UserProfile> profiles = result.getRecords();
        var windows = profileService.readCurrentWindowMetrics(
                profiles.stream().map(UserProfile::getUserId).toList(), LocalDateTime.now());
        List<WebDtos.UserListItem> items = profiles.stream()
                .map(profile -> toUserListItem(profile, windows.getOrDefault(profile.getUserId(), Map.of())))
                .toList();
        return page(items, result.getTotal(), safePage, safeSize);
    }

    /**
     * 组合用户基础信息、当日浏览、最近活跃时间、窗口指标、标签与分页事件。
     */
    public WebDtos.UserDetail userDetail(Long userId, int eventPage, int eventPageSize) {
        UserProfile profile = findUser(userId);
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime todayStart = now.toLocalDate().atStartOfDay();
        long todayViews = userEventMapper.selectCount(new LambdaQueryWrapper<UserEvent>()
                .eq(UserEvent::getUserId, userId)
                .eq(UserEvent::getEventType, "CONTENT_VIEW")
                .ge(UserEvent::getEffectiveEventTime, todayStart)
                .lt(UserEvent::getEffectiveEventTime, todayStart.plusDays(1)));
        UserEvent last = lastActivity(userId);
        Map<String, BigDecimal> window = new LinkedHashMap<>();
        profileService.getWindowMetrics(userId).forEach((key, value) -> window.put(canonicalMetric(key), value));
        List<String> tags = activeTags(userId);
        WebDtos.PageResponse<WebDtos.EventView> events = listUserEvents(
                userId, eventPage, eventPageSize, null, null, null);
        return new WebDtos.UserDetail(
                new WebDtos.UserProfileView(profile.getUserId(), profile.getNickname(), profile.getAvatar(),
                        profile.getStatus() == null ? 1 : profile.getStatus(), profile.getCreatedAt(), profile.getUpdatedAt()),
                last == null ? null : last.getEffectiveEventTime(), todayViews, window, tags, events);
    }

    /**
     * 读取用户基础画像；未设置状态时按启用状态 1 展示。
     */
    public WebDtos.UserProfileView userProfile(Long userId) {
        UserProfile profile = findUser(userId);
        return new WebDtos.UserProfileView(profile.getUserId(), profile.getNickname(), profile.getAvatar(),
                profile.getStatus() == null ? 1 : profile.getStatus(), profile.getCreatedAt(), profile.getUpdatedAt());
    }

    /**
     * 先验证用户画像存在，再按用户 ID 复用通用事件分页查询。
     */
    public WebDtos.PageResponse<WebDtos.EventView> listUserEvents(
            Long userId, int page, int pageSize, String eventType, String startTime, String endTime) {
        findUser(userId);
        return listEvents(page, pageSize, eventType, userId, startTime, endTime);
    }

    /**
     * 按事件类型、用户与有效事件时间筛选，并按有效事件时间倒序返回规范化分页。
     */
    public WebDtos.PageResponse<WebDtos.EventView> listEvents(
            int page, int pageSize, String eventType, Long userId, String startTime, String endTime) {
        int safePage = safePage(page);
        int safeSize = safePageSize(pageSize);
        LocalDateTime from = parseDateTime(startTime);
        LocalDateTime to = parseDateTime(endTime);
        IPage<UserEvent> result = userEventMapper.selectPage(
                new Page<>(safePage, safeSize),
                new LambdaQueryWrapper<UserEvent>()
                        .eq(hasText(eventType), UserEvent::getEventType, trim(eventType))
                        .eq(userId != null, UserEvent::getUserId, userId)
                        .ge(from != null, UserEvent::getEffectiveEventTime, from)
                        .le(to != null, UserEvent::getEffectiveEventTime, to)
                        .orderByDesc(UserEvent::getEffectiveEventTime));
        return page(result.getRecords().stream().map(this::toEventView).toList(),
                result.getTotal(), safePage, safeSize);
    }

    /**
     * 按业务 eventId 加载事件并转换为响应视图；不存在时抛出资源缺失异常。
     */
    public WebDtos.EventView event(String eventId) {
        UserEvent event = userEventMapper.selectOne(
                new LambdaQueryWrapper<UserEvent>().eq(UserEvent::getEventId, eventId));
        if (event == null) {
            throw new CampaignResourceNotFoundException("Event not found: " + eventId);
        }
        return toEventView(event);
    }

    /**
     * 按可选 Campaign、用户、渠道、状态与创建时间分页查询任务；无法解析的用户和日期条件不参与过滤。
     */
    public WebDtos.PageResponse<WebDtos.DeliveryListItem> listDeliveries(
            Long campaignId, int page, int pageSize, String userId, String channel, String status,
            String startTime, String endTime) {
        if (campaignId != null) {
            findCampaign(campaignId);
        }
        int safePage = safePage(page);
        int safeSize = safePageSize(pageSize);
        LocalDateTime from = parseDateTime(startTime);
        LocalDateTime to = parseDateTime(endTime);
        Long parsedUserId = parseLong(userId);
        IPage<DeliveryTask> result = deliveryTaskMapper.selectPage(
                new Page<>(safePage, safeSize),
                new LambdaQueryWrapper<DeliveryTask>()
                        .eq(campaignId != null, DeliveryTask::getCampaignId, campaignId)
                        .eq(parsedUserId != null, DeliveryTask::getUserId, parsedUserId)
                        .eq(hasText(channel), DeliveryTask::getChannel, trim(channel))
                        .eq(hasText(status), DeliveryTask::getStatus, trim(status))
                        .ge(from != null, DeliveryTask::getCreatedAt, from)
                        .le(to != null, DeliveryTask::getCreatedAt, to)
                        .orderByDesc(DeliveryTask::getCreatedAt));
        List<WebDtos.DeliveryListItem> items = result.getRecords().stream()
                .map(this::toDeliveryListItem)
                .toList();
        return page(items, result.getTotal(), safePage, safeSize);
    }

    /**
     * 加载触达任务及可选发送结果，并按时间倒序聚合点击和归因；任务不存在时抛出资源缺失异常。
     */
    public WebDtos.DeliveryDetail delivery(Long taskId) {
        DeliveryTask task = deliveryTaskMapper.selectById(taskId);
        if (task == null) {
            throw new CampaignResourceNotFoundException("Delivery task not found: " + taskId);
        }
        List<ClickEvent> clicks = clickEventMapper.selectValidByTask(taskId);
        List<AttributionRecord> attributions = attributionRecordMapper.selectList(
                new LambdaQueryWrapper<AttributionRecord>().eq(AttributionRecord::getTaskId, taskId)
                        .orderByDesc(AttributionRecord::getCreditedAt));
        return new WebDtos.DeliveryDetail(
                toDeliveryListItem(task),
                task.getFirstSendAttemptAt() == null ? null : toDeliveryRecordView(task),
                clicks.stream().map(this::toClickView).toList(),
                attributions.stream().map(this::toAttributionView).toList());
    }

    /**
     * 按可选 Campaign、用户、归因模型及起始入账时间分页查询归因记录。
     */
    public WebDtos.PageResponse<WebDtos.AttributionView> listAttributions(
            Long campaignId, int page, int pageSize, String userId, String model, String startTime) {
        if (campaignId != null) {
            findCampaign(campaignId);
        }
        int safePage = safePage(page);
        int safeSize = safePageSize(pageSize);
        Long parsedUserId = parseLong(userId);
        LocalDateTime from = parseDateTime(startTime);
        IPage<AttributionRecord> result = attributionRecordMapper.selectPage(
                new Page<>(safePage, safeSize),
                new LambdaQueryWrapper<AttributionRecord>()
                        .eq(campaignId != null, AttributionRecord::getCampaignId, campaignId)
                        .eq(parsedUserId != null, AttributionRecord::getUserId, parsedUserId)
                        .eq(hasText(model), AttributionRecord::getAttributionModel, trim(model))
                        .ge(from != null, AttributionRecord::getCreditedAt, from)
                        .orderByDesc(AttributionRecord::getCreditedAt));
        return page(result.getRecords().stream().map(this::toAttributionView).toList(),
                result.getTotal(), safePage, safeSize);
    }

    /**
     * 按主键读取归因记录，缺失时抛出资源不存在异常。
     */
    public WebDtos.AttributionView attribution(Long attributionId) {
        AttributionRecord record = attributionRecordMapper.selectById(attributionId);
        if (record == null) {
            throw new CampaignResourceNotFoundException("Attribution not found: " + attributionId);
        }
        return toAttributionView(record);
    }

    /**
     * 组合应用、MySQL、Redis 与 Kafka 状态；Kafka 当前为固定展示值，不代表实际连通性探测。
     */
    public WebDtos.SystemStatus systemStatus() {
        return new WebDtos.SystemStatus(
                "UP",
                mysqlStatus(),
                redisStatus(),
                kafkaStatus());
    }

    /**
     * 将 Campaign 持久化实体显式映射为控制台业务视图。
     */
    private WebDtos.CampaignView toCampaignView(Campaign campaign) {
        return new WebDtos.CampaignView(
                campaign.getId(), campaign.getName(), campaign.getDescription(), campaign.getStatus(),
                campaign.getTriggerType(), campaign.getChannel(), campaign.getEventTypes(),
                campaign.getCronExpression(), campaign.getDelaySeconds(), campaign.getUserDailyLimit(),
                campaign.getCampaignWeeklyLimit(), campaign.getStartTime(), campaign.getEndTime(),
                campaign.getNextTriggerAt(), campaign.getLastTriggerAt(), campaign.getCreatedAt(),
                campaign.getUpdatedAt(), campaign.getCreatedBy(), campaign.getSourceDraftId(),
                campaign.getBusinessVersion(), campaign.getApprovalStatus(), campaign.getApprovedVersion(),
                campaign.getReviewedBy(), campaign.getReviewedAt(), campaign.getReviewReason(),
                campaign.getMessageTemplate(), campaignProgress(List.of(campaign)).get(campaign.getId()));
    }

    /** Read only already-authorized IDs, in one batch. DONE ends selection, not necessarily delivery. */
    private Map<Long, WebDtos.CampaignProgress> campaignProgress(List<Campaign> authorized) {
        List<Long> ids = authorized.stream().filter(c -> "SCHEDULED".equals(c.getTriggerType()))
                .map(Campaign::getId).toList();
        if (ids.isEmpty()) return Map.of();
        String sql = """
                SELECT c.id,
                       (SELECT e.status FROM campaign_execution e
                        WHERE e.campaign_id = c.id ORDER BY e.id DESC LIMIT 1) AS execution_status,
                       COUNT(t.id) AS tasks,
                       COUNT(CASE WHEN t.status IN ('PENDING','PROCESSING','WAIT_RETRY') THEN 1 END) AS open_tasks
                FROM campaign c LEFT JOIN delivery_task t ON t.campaign_id = c.id
                WHERE c.id IN (%s) GROUP BY c.id
                """.formatted(String.join(",", Collections.nCopies(ids.size(), "?")));
        Map<Long, WebDtos.CampaignProgress> progress = new LinkedHashMap<>();
        jdbcTemplate.query(sql, rs -> {
            progress.put(rs.getLong("id"), new WebDtos.CampaignProgress(rs.getString("execution_status"),
                    rs.getLong("tasks"), rs.getLong("open_tasks")));
        }, ids.toArray());
        return progress;
    }

    /**
     * 解析规则配置 JSON 并将 enabled 数值转换为布尔值，生成规则展示对象。
     */
    private WebDtos.RuleView toRuleView(CampaignRule rule) {
        return new WebDtos.RuleView(
                rule.getId(), rule.getRuleName(), rule.getRuleType(), parseJson(rule.getRuleConfig()),
                rule.getPriority(), Objects.equals(rule.getEnabled(), 1));
    }

    /**
     * 为基础画像加载窗口指标、最新事件时间与有效标签，组成用户列表项。
     */
    private WebDtos.UserListItem toUserListItem(UserProfile profile, Map<String, BigDecimal> metrics) {
        UserEvent lastEvent = lastActivity(profile.getUserId());
        return new WebDtos.UserListItem(
                profile.getUserId(), profile.getNickname(), profile.getAvatar(),
                profile.getStatus() == null ? 1 : profile.getStatus(),
                lastEvent == null ? null : lastEvent.getEffectiveEventTime(),
                metrics.get(BehaviorWindow.ACTIVE_DAYS), metrics.get(BehaviorWindow.ORDER_COUNT),
                metrics.get(BehaviorWindow.SPEND), activeTags(profile.getUserId()));
    }

    /**
     * 映射事件事实、接收时间、修正时间及 JSON 属性，供控制台查看原始与有效事件时间。
     */
    private WebDtos.EventView toEventView(UserEvent event) {
        return new WebDtos.EventView(
                event.getId(), event.getEventId(), event.getUserId(), event.getEventType(), event.getTargetId(),
                event.getEventTime(), event.getReceivedAt(), event.getEffectiveEventTime(),
                Objects.equals(event.getClockSkew(), 1), parseJson(event.getProperties()));
    }

    /**
     * 为触达任务补充 Campaign 名称及可选发送时间，转换为列表视图；不在列表中展开消息正文。
     */
    private WebDtos.DeliveryListItem toDeliveryListItem(DeliveryTask task) {
        Campaign campaign = campaignMapper.selectById(task.getCampaignId());
        return new WebDtos.DeliveryListItem(
                task.getId(), task.getCampaignId(), campaign == null ? "Campaign " + task.getCampaignId() : campaign.getName(),
                task.getUserId(), task.getChannel(), task.getStatus(), task.getDispatchStatus(), task.getRetryCount(),
                task.getTriggerEventId(), task.getCreatedAt(), task.getSentAt());
    }

    /**
     * 将任务发送结果转换为包含渠道、状态和发送时间的控制台视图。
     */
    private WebDtos.DeliveryRecordView toDeliveryRecordView(DeliveryTask task) {
        // Keep the record response envelope; the removed record identity is explicitly null.
        return new WebDtos.DeliveryRecordView(
                null, task.getId(), task.getCampaignId(), task.getUserId(), task.getChannel(),
                task.getStatus(), task.getSentAt(), task.getLastError());
    }

    /**
     * 将点击记录及 JSON 属性转换为控制台点击视图。
     */
    private WebDtos.ClickView toClickView(ClickEvent click) {
        return new WebDtos.ClickView(click.getId(), click.getTaskId(), click.getUserId(), click.getClickSource(),
                click.getClickTime(), parseJson(click.getProperties()));
    }

    /**
     * 将归因实体转换为控制台视图，保留触达关联、模型及入账信息。
     */
    private WebDtos.AttributionView toAttributionView(AttributionRecord record) {
        Campaign campaign = record.getCampaignId() == null ? null : campaignMapper.selectById(record.getCampaignId());
        return new WebDtos.AttributionView(
                record.getId(), record.getUserId(), record.getCampaignId(),
                campaign == null ? (record.getCampaignId() == null ? null : "Campaign " + record.getCampaignId()) : campaign.getName(),
                record.getClickEventId(), record.getTargetEventId(), record.getTaskId(), record.getAttributionModel(),
                record.getAttributionWindowHours(), record.getCreditedAt());
    }

    private UserEvent lastActivity(Long userId) {
        return userEventMapper.selectOne(new LambdaQueryWrapper<UserEvent>()
                .eq(UserEvent::getUserId, userId)
                .in(UserEvent::getEventType, "CONTENT_VIEW", "ADD_CART")
                .orderByDesc(UserEvent::getEffectiveEventTime).last("LIMIT 1"));
    }

    /**
     * Read the latest tag values for compatibility with existing API callers.
     */
    private List<String> activeTags(Long userId) {
        List<UserTag> rows = userTagMapper.selectList(
                new LambdaQueryWrapper<UserTag>().eq(UserTag::getUserId, userId)
                        .orderByDesc(UserTag::getCalculatedAt));
        Map<String, String> latest = new LinkedHashMap<>();
        for (UserTag row : rows) {
            if (!latest.containsKey(row.getTagName())) latest.put(row.getTagName(), row.getTagValue());
        }
        return latest.entrySet().stream().filter(tag -> "1".equals(tag.getValue())).map(Map.Entry::getKey).toList();
    }

    /**
     * 每次读取通过权威计算器刷新事实快照，保持与 Agent 的去重和比率定义一致。
     */
    private PerformanceNumbers performanceNumbers(Long campaignId) {
        CampaignPerformanceSummary s = performanceCalculator.readCurrent(campaignId);
        long attributedRecords = attributionRecordMapper.countValidAttributions(campaignId);
        return new PerformanceNumbers(nz(s.getTargetAudienceCount()), nz(s.getSentCount()),
                nz(s.getDeliveredCount()), nz(s.getClickedCount()), nz(s.getConvertedCount()),
                attributedRecords, nz(s.getUnsubscribeCount()),
                s.getDeliveryRate(), s.getClickRate(), s.getConversionRate(), s.getUnsubscribeRate(),
                s.getCalculatedAt());
    }

    private static long nz(Long value) {
        return value == null ? 0L : value;
    }

    private CampaignDraft draftSource(Campaign campaign) {
        if (campaign.getSourceDraftId() == null) return null;
        return jdbcTemplate.query("SELECT * FROM campaign_ai_draft WHERE id = ?", rs -> {
            if (!rs.next()) return null;
            CampaignDraft draft = new CampaignDraft();
            draft.setId(rs.getLong("id"));
            long estimate = rs.getLong("estimated_audience_count");
            draft.setEstimatedAudienceCount(rs.wasNull() ? null : estimate);
            draft.setProfileDataVersion(rs.getString("profile_data_version"));
            java.sql.Timestamp preview = rs.getTimestamp("preview_at");
            draft.setPreviewAt(preview == null ? null : preview.toLocalDateTime());
            return draft;
        }, campaign.getSourceDraftId());
    }

    /**
     * 按主键加载 Campaign；不存在时抛出可映射为 404 的资源异常。
     */
    private Campaign findCampaign(Long campaignId) {
        Campaign campaign = campaignMapper.selectById(campaignId);
        if (campaign == null) {
            throw new CampaignResourceNotFoundException("Campaign not found: " + campaignId);
        }
        return campaign;
    }

    /** Operators only see their own campaigns; a null owner filter is reserved for reviewers. */
    private Campaign findCampaignScoped(Long campaignId, Long ownerFilter) {
        Campaign campaign = findCampaign(campaignId);
        if (ownerFilter != null && !ownerFilter.equals(campaign.getCreatedBy())) {
            throw new CampaignResourceNotFoundException("Campaign not found: " + campaignId);
        }
        return campaign;
    }

    /**
     * 按业务用户 ID 加载画像；不存在时抛出可映射为 404 的资源异常。
     */
    private UserProfile findUser(Long userId) {
        UserProfile profile = userProfileMapper.selectOne(
                new LambdaQueryWrapper<UserProfile>().eq(UserProfile::getUserId, userId));
        if (profile == null) {
            throw new CampaignResourceNotFoundException("User not found: " + userId);
        }
        return profile;
    }

    /**
     * 把统计结果对齐到起始小时，生成指定数量的连续小时桶并为缺失桶补零。
     */
    private List<WebDtos.TrendPoint> hourlyTrend(String sql, LocalDateTime from, int buckets) {
        Map<String, Long> values = queryBuckets(sql, from);
        LocalDateTime start = from.withMinute(0).withSecond(0).withNano(0);
        List<WebDtos.TrendPoint> output = new ArrayList<>();
        for (int i = 0; i < buckets; i++) {
            LocalDateTime bucket = start.plusHours(i);
            output.add(new WebDtos.TrendPoint(bucket.format(HOUR_LABEL),
                    values.getOrDefault(bucket.toLocalDate().toString() + " " + String.format("%02d", bucket.getHour()) + ":00:00", 0L)));
        }
        return output;
    }

    /**
     * 从起始日期生成指定数量的连续日桶，并为没有统计值的日期补零。
     */
    private List<WebDtos.TrendPoint> dailyTrend(String sql, LocalDateTime from, int buckets) {
        Map<String, Long> values = queryBuckets(sql, from);
        LocalDate start = from.toLocalDate();
        List<WebDtos.TrendPoint> output = new ArrayList<>();
        for (int i = 0; i < buckets; i++) {
            LocalDate bucket = start.plusDays(i);
            output.add(new WebDtos.TrendPoint(bucket.format(DAY_LABEL),
                    values.getOrDefault(bucket.toString(), 0L)));
        }
        return output;
    }

    /**
     * 执行固定趋势 SQL 并合并同名桶；数据库访问异常时记录调试日志并返回空映射。
     */
    private Map<String, Long> queryBuckets(String sql, LocalDateTime from) {
        try {
            return jdbcTemplate.queryForList(sql, from).stream().collect(Collectors.toMap(
                    row -> string(row.get("bucket")),
                    row -> number(row.get("value")),
                    Long::sum,
                    LinkedHashMap::new));
        } catch (DataAccessException e) {
            log.debug("Trend query failed: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * 执行带绑定参数的计数 SQL；无结果或数据库访问失败时返回零，供控制台降级展示。
     */
    private long count(String sql, Object... args) {
        try {
            Number value = jdbcTemplate.queryForObject(sql, Number.class, args);
            return value == null ? 0 : value.longValue();
        } catch (DataAccessException e) {
            log.debug("Count query failed: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 执行 SELECT 1 探测 MySQL，成功返回 UP，数据库访问异常时返回 DOWN。
     */
    private String mysqlStatus() {
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return "UP";
        } catch (DataAccessException e) {
            return "DOWN";
        }
    }

    /**
     * 检查 Redisson 生命周期并执行键计数探测；客户端关闭或任意访问失败时返回 DOWN。
     */
    private String redisStatus() {
        try {
            if (redissonClient.isShutdown() || redissonClient.isShuttingDown()) {
                return "DOWN";
            }
            redissonClient.getKeys().count();
            return "UP";
        } catch (Exception e) {
            return "DOWN";
        }
    }

    /**
     * 返回当前控制台约定的固定 UP 展示值；此方法尚未执行 Kafka 连通性探测。
     */
    private String kafkaStatus() {
        return "UP";
    }

    /**
     * 解析展示用 JSON：对象保留键值，非对象包装为 value，非法文本包装为 raw，空输入返回空映射。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(String json) {
        if (!hasText(json)) {
            return Map.of();
        }
        try {
            Object parsed = JsonUtil.fromJson(json, Object.class);
            if (parsed instanceof Map<?, ?> map) {
                Map<String, Object> result = new LinkedHashMap<>();
                map.forEach((key, value) -> result.put(String.valueOf(key), value));
                return result;
            }
            return Map.of("value", parsed);
        } catch (RuntimeException e) {
            return Map.of("raw", json);
        }
    }

    /**
     * 将指标代码转换为用户详情 API 字段名。
     */
    private String canonicalMetric(String key) {
        return switch (key) {
            case BehaviorWindow.ACTIVE_DAYS -> "activeDays7d";
            case BehaviorWindow.ORDER_COUNT -> "orderCount30d";
            case BehaviorWindow.SPEND -> "spend30d";
            default -> key;
        };
    }

    /**
     * 使用列表、总数及规范化分页参数构造响应，按向上取整计算总页数；无数据时为零页。
     */
    private <T> WebDtos.PageResponse<T> page(List<T> items, long total, int page, int pageSize) {
        return new WebDtos.PageResponse<>(items, page, pageSize, total,
                total == 0 ? 0 : (int) Math.ceil((double) total / pageSize));
    }

    /**
     * 把页码下限限定为 1，保证数据库分页偏移有效。
     */
    private int safePage(int page) {
        return Math.max(page, 1);
    }

    /**
     * 把每页条数限制在 1 到 100 之间。
     */
    private int safePageSize(int pageSize) {
        return Math.min(Math.max(pageSize, 1), 100);
    }

    /**
     * 判断字符串非 null 且包含非空白字符。
     */
    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * 去掉字符串首尾空白，null 输入仍返回 null。
     */
    private String trim(String value) {
        return value == null ? null : value.trim();
    }

    /**
     * 依次尝试解析本地日期时间和日期零点；空白或非法输入返回 null，表示不启用该筛选条件。
     */
    private LocalDateTime parseDateTime(String value) {
        if (!hasText(value)) {
            return null;
        }
        try {
            return LocalDateTime.parse(value.trim());
        } catch (RuntimeException ignored) {
            try {
                return LocalDate.parse(value.trim()).atStartOfDay();
            } catch (RuntimeException ignoredAgain) {
                return null;
            }
        }
    }

    /**
     * 解析去除首尾空白的整数文本；空白或格式非法时返回 null。
     */
    private Long parseLong(String value) {
        if (!hasText(value)) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 将 JDBC 数值或整数字符串转换为 long；缺失或无法解析时返回零。
     */
    private long number(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return value == null ? 0 : Long.parseLong(value.toString());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /**
     * 保留数据库字段的 null 语义，非空值委托 number 转换。
     */
    private Long numberObject(Object value) {
        return value == null ? null : number(value);
    }

    /**
     * 将非空字段转换为 Integer，空值保留 null。
     */
    private Integer integer(Object value) {
        return value == null ? null : (int) number(value);
    }

    /**
     * 保留原布尔值；非空文本仅将 1 或忽略大小写的 true 识别为真，空值返回 null。
     */
    private Boolean bool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value == null ? null : "1".equals(value.toString()) || "true".equalsIgnoreCase(value.toString());
    }

    /**
     * 计算四位小数、四舍五入的展示比率；分母非正时返回四位小数的零。
     */
    private BigDecimal ratio(long numerator, long denominator) {
        if (denominator <= 0) {
            return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf((double) numerator / denominator).setScale(4, RoundingMode.HALF_UP);
    }

    /**
     * 兼容 LocalDateTime、SQL Timestamp 及时间文本；空值或解析失败返回 null。
     */
    private LocalDateTime localDateTime(Object value) {
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        if (value == null) {
            return null;
        }
        try {
            return LocalDateTime.parse(value.toString().replace(' ', 'T'));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 把非空数据库值转换为字符串，空值保留 null。
     */
    private String string(Object value) {
        return value == null ? null : value.toString();
    }

    private record PerformanceNumbers(
            long audience,
            long sent,
            long delivered,
            long clicked,
            long converted,
            long attributedRecords,
            long unsubscribed,
            BigDecimal deliveryRate,
            BigDecimal clickRate,
            BigDecimal conversionRate,
            BigDecimal unsubscribeRate,
            LocalDateTime calculatedAt
    ) {
        private WebDtos.DeliverySummary toDeliverySummary() {
            return new WebDtos.DeliverySummary(sent, delivered, clicked, converted,
                    deliveryRate, clickRate, conversionRate);
        }

        private WebDtos.PerformanceView toView(Campaign campaign, CampaignDraft source) {
            return new WebDtos.PerformanceView(campaign.getId(), audience, sent, delivered, clicked, converted,
                    unsubscribed, attributedRecords,
                    source == null ? null : source.getEstimatedAudienceCount(),
                    source == null ? null : source.getPreviewAt(),
                    campaign.getApprovalStatus(),
                    deliveryRate, clickRate, conversionRate, unsubscribeRate, calculatedAt);
        }
    }
}
