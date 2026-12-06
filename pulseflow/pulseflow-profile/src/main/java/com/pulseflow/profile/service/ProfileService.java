package com.pulseflow.profile.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.entity.UserBehaviorSummary;
import com.pulseflow.entity.UserTag;
import com.pulseflow.mapper.UserBehaviorSummaryMapper;
import com.pulseflow.mapper.UserTagMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.BatchOptions;
import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.redisson.api.RMapAsync;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class ProfileService {
    private static final int BATCH_SIZE = 500;
    private static final String WINDOW_KEY = "user:window:";

    private final RedissonClient redissonClient;
    private final UserBehaviorSummaryMapper behaviorSummaryMapper;
    private final UserTagMapper userTagMapper;
    private final Duration windowCacheTtl;

    public ProfileService(RedissonClient redissonClient, UserBehaviorSummaryMapper behaviorSummaryMapper,
                          UserTagMapper userTagMapper,
                          @Value("${pulseflow.metrics.window-cache-ttl-seconds:600}") long cacheTtlSeconds) {
        if (cacheTtlSeconds <= 0) throw new IllegalArgumentException("Window cache TTL must be positive");
        this.redissonClient = redissonClient;
        this.behaviorSummaryMapper = behaviorSummaryMapper;
        this.userTagMapper = userTagMapper;
        this.windowCacheTtl = Duration.ofSeconds(cacheTtlSeconds);
    }

    public boolean windowsReady(LocalDate today) {
        return behaviorSummaryMapper.isReady(today);
    }

    public Map<String, BigDecimal> getWindowMetrics(Long userId) {
        return readCurrentWindowMetrics(List.of(userId), LocalDateTime.now()).getOrDefault(userId, Map.of());
    }

    /** A missing user has no complete result for the requested business day. */
    public Map<Long, Map<String, BigDecimal>> readCurrentWindowMetrics(List<Long> userIds, LocalDateTime now) {
        BehaviorWindow window = new BehaviorWindow(now.toLocalDate());
        boolean cacheToday = window.today().equals(LocalDate.now());
        Map<Long, Map<String, BigDecimal>> result = new HashMap<>();
        List<Long> distinctIds = new ArrayList<>(new LinkedHashSet<>(userIds));
        for (int offset = 0; offset < distinctIds.size(); offset += BATCH_SIZE) {
            List<Long> page = distinctIds.subList(offset, Math.min(offset + BATCH_SIZE, distinctIds.size()));
            if (cacheToday) result.putAll(readCachedWindows(page));
            List<Long> misses = page.stream().filter(id -> !result.containsKey(id)).toList();
            if (misses.isEmpty()) continue;
            Map<Long, Map<String, BigDecimal>> loaded = readStoredWindows(misses, window);
            cacheWindowMetrics(loaded, window);
            result.putAll(loaded);
        }
        if (cacheToday && !window.today().equals(LocalDate.now())) {
            throw new IllegalStateException("Calendar date changed while reading window metrics");
        }
        return result;
    }

    private Map<Long, Map<String, BigDecimal>> readCachedWindows(List<Long> userIds) {
        try {
            RBatch batch = redissonClient.createBatch();
            Map<Long, RFuture<Map<String, String>>> reads = new LinkedHashMap<>();
            for (Long userId : userIds) {
                reads.put(userId, batch.<String, String>getMap(WINDOW_KEY + userId, StringCodec.INSTANCE)
                        .getAllAsync(BehaviorWindow.METRIC_TYPES));
            }
            batch.execute();
            Map<Long, Map<String, BigDecimal>> hits = new HashMap<>();
            reads.forEach((userId, read) -> {
                Map<String, String> fields = read.toCompletableFuture().join();
                if (!fields.keySet().containsAll(BehaviorWindow.METRIC_TYPES)) return;
                Map<String, BigDecimal> values = new HashMap<>();
                try {
                    fields.forEach((type, value) -> values.put(type, new BigDecimal(value)));
                    hits.put(userId, values);
                } catch (NumberFormatException e) {
                    log.debug("Invalid decimal in window cache for user {}", userId, e);
                }
            });
            return hits;
        } catch (RuntimeException e) {
            log.warn("Window cache read failed for {} users, using MySQL", userIds.size(), e);
            return Map.of();
        }
    }

    private Map<Long, Map<String, BigDecimal>> readStoredWindows(List<Long> userIds, BehaviorWindow window) {
        Map<Long, Map<String, BigDecimal>> loaded = new LinkedHashMap<>();
        for (UserBehaviorSummary row : behaviorSummaryMapper.selectCurrentWindows(userIds,
                window.today().atStartOfDay(), window.endExclusive(), window.activityStart(), window.purchaseStart())) {
            if (row.getMetricValue() != null) {
                loaded.computeIfAbsent(row.getUserId(), ignored -> new HashMap<>())
                        .put(row.getMetricType(), row.getMetricValue());
            }
        }
        loaded.values().removeIf(values -> !values.keySet().containsAll(BehaviorWindow.METRIC_TYPES));
        return loaded;
    }

    /** Sync a committed page or a page of read-through fills. */
    public void cacheWindowMetrics(Map<Long, Map<String, BigDecimal>> metrics, BehaviorWindow window) {
        if (metrics.isEmpty() || !window.today().equals(LocalDate.now())) return;
        Instant midnight = window.endExclusive().atZone(ZoneId.systemDefault()).toInstant();
        Instant expiry = Instant.now().plus(windowCacheTtl);
        if (expiry.isAfter(midnight)) expiry = midnight;
        try {
            // Replace the legacy hash alongside the write and expiry in the same Redis batch.
            RBatch batch = redissonClient.createBatch(
                    BatchOptions.defaults().executionMode(BatchOptions.ExecutionMode.IN_MEMORY_ATOMIC));
            for (var entry : metrics.entrySet()) {
                Map<String, String> fields = new HashMap<>();
                entry.getValue().forEach((type, value) -> fields.put(type, value.toPlainString()));
                RMapAsync<String, String> hash = batch.getMap(WINDOW_KEY + entry.getKey(), StringCodec.INSTANCE);
                hash.deleteAsync();
                hash.putAllAsync(fields);
                hash.expireAsync(expiry);
            }
            batch.execute();
        } catch (RuntimeException e) {
            log.warn("Window cache sync failed for {} (first user {}, {} users)", window.today(),
                    metrics.keySet().iterator().next(), metrics.size(), e);
        }
    }

    public List<UserTag> getUserTags(Long userId) {
        return userTagMapper.selectList(new LambdaQueryWrapper<UserTag>()
                .eq(UserTag::getUserId, userId)
                .orderByDesc(UserTag::getCalculatedAt));
    }

    /** Tag history keeps both matches and removals, so read the latest value. */
    public boolean hasTag(Long userId, String tagName) {
        UserTag tag = userTagMapper.selectOne(new LambdaQueryWrapper<UserTag>()
                .eq(UserTag::getUserId, userId)
                .eq(UserTag::getTagName, tagName)
                .orderByDesc(UserTag::getCalculatedAt)
                .last("LIMIT 1"));
        return tag != null && "1".equals(tag.getTagValue());
    }
}
