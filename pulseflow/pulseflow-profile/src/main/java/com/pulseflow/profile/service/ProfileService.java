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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
public class ProfileService {
    private static final int BATCH_SIZE = 500;
    private static final String WINDOW_KEY = "user:window:";
    private static final String CALCULATED_AT = "calculated_at";
    private static final Set<String> CACHE_FIELDS =
            Set.of(BehaviorWindow.ACTIVE_DAYS, BehaviorWindow.ORDER_COUNT, BehaviorWindow.SPEND, CALCULATED_AT);

    private final RedissonClient redissonClient;
    private final UserBehaviorSummaryMapper behaviorSummaryMapper;
    private final UserTagMapper userTagMapper;
    private final Duration windowCacheTtl;
    private final Duration windowMaxAge;

    public ProfileService(RedissonClient redissonClient, UserBehaviorSummaryMapper behaviorSummaryMapper,
                          UserTagMapper userTagMapper,
                          @Value("${pulseflow.metrics.window-cache-ttl-seconds:600}") long cacheTtlSeconds,
                          @Value("${pulseflow.metrics.window-max-age-seconds:900}") long maxAgeSeconds) {
        if (cacheTtlSeconds <= 0) throw new IllegalArgumentException("Window cache TTL must be positive");
        if (maxAgeSeconds <= 0) throw new IllegalArgumentException("Window metric maximum age must be positive");
        this.redissonClient = redissonClient;
        this.behaviorSummaryMapper = behaviorSummaryMapper;
        this.userTagMapper = userTagMapper;
        this.windowCacheTtl = Duration.ofSeconds(cacheTtlSeconds);
        this.windowMaxAge = Duration.ofSeconds(maxAgeSeconds);
    }

    public Map<String, BigDecimal> getWindowMetrics(Long userId) {
        return readCurrentWindowMetrics(List.of(userId), LocalDateTime.now()).getOrDefault(userId, Map.of());
    }

    /** Marketing can evaluate a page only when every account has a usable window. */
    public Map<Long, Map<String, BigDecimal>> requireWindowMetrics(List<Long> userIds, LocalDateTime now) {
        Map<Long, Map<String, BigDecimal>> windows = readWindows(userIds, now.minus(windowMaxAge), now);
        if (!windows.keySet().containsAll(userIds)) throw new WindowMetricsUnavailableException();
        return windows;
    }

    /** A missing user has no complete result within the configured age limit. */
    public Map<Long, Map<String, BigDecimal>> readCurrentWindowMetrics(List<Long> userIds, LocalDateTime now) {
        return readWindows(userIds, now.minus(windowMaxAge), now);
    }

    private Map<Long, Map<String, BigDecimal>> readWindows(List<Long> userIds,
                                                           LocalDateTime earliest, LocalDateTime now) {
        Map<Long, Map<String, BigDecimal>> result = new HashMap<>();
        List<Long> distinctIds = new ArrayList<>(new LinkedHashSet<>(userIds));
        for (int offset = 0; offset < distinctIds.size(); offset += BATCH_SIZE) {
            List<Long> page = distinctIds.subList(offset, Math.min(offset + BATCH_SIZE, distinctIds.size()));
            result.putAll(readCachedWindows(page, earliest, now));
            List<Long> misses = page.stream().filter(id -> !result.containsKey(id)).toList();
            if (misses.isEmpty()) continue;
            Map<Long, CalculatedWindow> loaded = readStoredWindows(misses, earliest, now);
            writeWindowCache(loaded);
            loaded.forEach((userId, snapshot) -> result.put(userId, snapshot.values()));
        }
        return result;
    }

    private Map<Long, Map<String, BigDecimal>> readCachedWindows(List<Long> userIds,
                                                               LocalDateTime earliest, LocalDateTime now) {
        try {
            RBatch batch = redissonClient.createBatch();
            Map<Long, RFuture<Map<String, String>>> reads = new LinkedHashMap<>();
            for (Long userId : userIds) {
                reads.put(userId, batch.<String, String>getMap(WINDOW_KEY + userId, StringCodec.INSTANCE)
                        .getAllAsync(CACHE_FIELDS));
            }
            batch.execute();
            Map<Long, Map<String, BigDecimal>> hits = new HashMap<>();
            reads.forEach((userId, read) -> {
                Map<String, String> fields = read.toCompletableFuture().join();
                if (!fields.keySet().containsAll(CACHE_FIELDS)) return;
                try {
                    LocalDateTime calculatedAt = LocalDateTime.parse(fields.get(CALCULATED_AT));
                    if (!fresh(calculatedAt, earliest, now)) return;
                    Map<String, BigDecimal> values = new HashMap<>();
                    for (String type : BehaviorWindow.METRIC_TYPES) {
                        values.put(type, new BigDecimal(fields.get(type)));
                    }
                    hits.put(userId, values);
                } catch (DateTimeParseException | NumberFormatException e) {
                    log.debug("Invalid window cache for user {}", userId, e);
                }
            });
            return hits;
        } catch (RuntimeException e) {
            log.warn("Window cache read failed for {} users, using MySQL", userIds.size(), e);
            return Map.of();
        }
    }

    private Map<Long, CalculatedWindow> readStoredWindows(List<Long> userIds,
                                                        LocalDateTime earliest, LocalDateTime now) {
        Map<Long, CalculatedWindow> loaded = new LinkedHashMap<>();
        for (UserBehaviorSummary row : behaviorSummaryMapper.selectFreshWindows(userIds, earliest, now)) {
            if (fresh(row.getCalculatedAt(), earliest, now)) {
                loaded.computeIfAbsent(row.getUserId(),
                        ignored -> new CalculatedWindow(row.getCalculatedAt(), new HashMap<>()))
                        .values().put(row.getMetricType(), row.getMetricValue());
            }
        }
        loaded.values().removeIf(snapshot -> !snapshot.values().keySet().containsAll(BehaviorWindow.METRIC_TYPES));
        return loaded;
    }

    /** Sync a committed page using the calculation time persisted alongside its values. */
    public void cacheWindowMetrics(Map<Long, Map<String, BigDecimal>> metrics, LocalDateTime calculatedAt) {
        Map<Long, CalculatedWindow> committed = new LinkedHashMap<>();
        metrics.forEach((userId, values) -> committed.put(userId, new CalculatedWindow(calculatedAt, values)));
        writeWindowCache(committed);
    }

    private void writeWindowCache(Map<Long, CalculatedWindow> metrics) {
        if (metrics.isEmpty()) return;
        ZoneId zone = ZoneId.systemDefault();
        Instant writtenAt = Instant.now();
        LocalDateTime now = LocalDateTime.ofInstant(writtenAt, zone);
        LocalDateTime earliest = now.minus(windowMaxAge);
        Instant ttlDeadline = writtenAt.plus(windowCacheTtl);
        try {
            // Replace the legacy hash alongside the write and expiry in the same Redis batch.
            RBatch batch = redissonClient.createBatch(
                    BatchOptions.defaults().executionMode(BatchOptions.ExecutionMode.IN_MEMORY_ATOMIC));
            for (var entry : metrics.entrySet()) {
                CalculatedWindow snapshot = entry.getValue();
                if (!fresh(snapshot.calculatedAt(), earliest, now)) continue;
                Map<String, String> fields = new HashMap<>();
                snapshot.values().forEach((type, value) -> fields.put(type, value.toPlainString()));
                fields.put(CALCULATED_AT, snapshot.calculatedAt().toString());
                Instant staleAt = snapshot.calculatedAt().plus(windowMaxAge).atZone(zone).toInstant();
                RMapAsync<String, String> hash = batch.getMap(WINDOW_KEY + entry.getKey(), StringCodec.INSTANCE);
                hash.deleteAsync();
                hash.putAllAsync(fields);
                hash.expireAsync(ttlDeadline.isBefore(staleAt) ? ttlDeadline : staleAt);
            }
            batch.execute();
        } catch (RuntimeException e) {
            log.warn("Window cache sync failed for {} users (first user {})",
                    metrics.size(), metrics.keySet().iterator().next(), e);
        }
    }

    private static boolean fresh(LocalDateTime calculatedAt, LocalDateTime earliest, LocalDateTime now) {
        return !calculatedAt.isBefore(earliest) && !calculatedAt.isAfter(now);
    }

    private record CalculatedWindow(LocalDateTime calculatedAt, Map<String, BigDecimal> values) {}

    public static class WindowMetricsUnavailableException extends IllegalStateException {
        public WindowMetricsUnavailableException() {
            super("Window metrics are incomplete or stale");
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
