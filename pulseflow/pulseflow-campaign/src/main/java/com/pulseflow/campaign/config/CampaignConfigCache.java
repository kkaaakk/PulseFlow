package com.pulseflow.campaign.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.pulseflow.common.enums.TriggerType;
import com.pulseflow.common.util.JsonUtil;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Slf4j
@Component
class CampaignConfigCache {
    static final String KEY_PREFIX = "campaign:config:";
    static final String INVALIDATION_TOPIC = "campaign:config-invalidation";

    private final CampaignConfigProperties properties;
    private final RedissonClient redisson;
    private final CampaignConfigMetrics metrics;
    private final Cache<Key, Snapshot> local;
    private final String instanceId;
    private Integer listenerId;

    CampaignConfigCache(CampaignConfigProperties properties, RedissonClient redisson, CampaignConfigMetrics metrics) {
        this.properties = properties;
        this.redisson = redisson;
        this.metrics = metrics;
        local = properties.configMode().usesLocalCache() ? buildLocal(properties) : null;
        instanceId = local == null ? null : UUID.randomUUID().toString();
        if (local != null) metrics.monitor(local);
    }

    List<CampaignConfig> read(TriggerType trigger, String eventType, Supplier<List<CampaignConfig>> query) {
        Key key = new Key(trigger, eventType);
        Snapshot snapshot = local == null ? load(key, query) : local.get(key, missing -> load(missing, query));
        return snapshot.configs().stream().map(CampaignConfig::detached).toList();
    }

    private Snapshot load(Key key, Supplier<List<CampaignConfig>> query) {
        boolean redisValues = properties.configMode().usesRedisValues();
        if (redisValues) {
            Snapshot cached = readRedis(key);
            if (cached != null) return cached;
        }

        // A read racing an invalidation may finish late. Its lifetime starts before the DB read.
        Duration ttl = redisValues ? properties.redisTtl() : properties.localTtl();
        long expiresAt = System.currentTimeMillis() + ttl.toMillis();
        Snapshot snapshot = new Snapshot(expiresAt, query.get());
        if (redisValues) writeRedis(key, snapshot);
        return snapshot;
    }

    private Snapshot readRedis(Key key) {
        try {
            String json = bucket(key).get();
            Snapshot snapshot = json == null ? null : JsonUtil.fromJson(json, Snapshot.class);
            if (snapshot != null && snapshot.remainingMillis() > 0) {
                metrics.redisHit.increment();
                return snapshot;
            }
            metrics.redisMiss.increment();
        } catch (RuntimeException e) {
            metrics.redisError.increment();
            log.warn("Campaign config Redis read failed. Loading from MySQL", e);
        }
        return null;
    }

    private void writeRedis(Key key, Snapshot snapshot) {
        try {
            String json = JsonUtil.toJson(snapshot);
            long remainingMillis = snapshot.remainingMillis();
            if (remainingMillis > 0) {
                bucket(key).set(json, Duration.ofMillis(remainingMillis));
            }
        } catch (RuntimeException e) {
            log.warn("Campaign config Redis fill failed", e);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void afterConfigChange(CampaignConfigChanged event) {
        clear();
    }

    void clear() {
        if (properties.configMode().usesRedisValues()) {
            try {
                redisson.getKeys().deleteByPattern(KEY_PREFIX + "*");
            } catch (RuntimeException e) {
                log.warn("Campaign config Redis invalidation failed. Redis TTL will expire entries", e);
            }
        }
        if (local != null) {
            local.invalidateAll();
            try {
                topic().publish(instanceId);
            } catch (RuntimeException e) {
                log.warn("Campaign config invalidation broadcast failed. Local TTL will expire peers' entries", e);
            }
        }
    }

    @PostConstruct
    void subscribe() {
        if (local == null) return;
        try {
            listenerId = topic().addListener(String.class, (channel, sender) -> {
                if (!instanceId.equals(sender)) local.invalidateAll();
            });
        } catch (RuntimeException e) {
            log.warn("Campaign config invalidation subscription failed. Local TTL will expire entries", e);
        }
    }

    @PreDestroy
    void unsubscribe() {
        if (listenerId == null) return;
        try {
            topic().removeListener(listenerId);
        } catch (RuntimeException e) {
            log.warn("Campaign config invalidation listener removal failed", e);
        }
    }

    private RTopic topic() {
        return redisson.getTopic(INVALIDATION_TOPIC, StringCodec.INSTANCE);
    }

    private RBucket<String> bucket(Key key) {
        return redisson.getBucket(KEY_PREFIX + key.trigger() + ":" + key.eventType(), StringCodec.INSTANCE);
    }

    private static Cache<Key, Snapshot> buildLocal(CampaignConfigProperties properties) {
        long localTtlMillis = properties.localTtl().toMillis();
        return Caffeine.newBuilder()
                .maximumSize(properties.localMaxSize())
                .recordStats()
                // Write-based expiry capped by the original snapshot deadline, including after an L2 hit.
                .expireAfter(new Expiry<Key, Snapshot>() {
                    @Override
                    public long expireAfterCreate(Key key, Snapshot value, long now) {
                        long remaining = Math.min(localTtlMillis, value.remainingMillis());
                        return TimeUnit.MILLISECONDS.toNanos(Math.max(remaining, 0));
                    }

                    @Override
                    public long expireAfterUpdate(Key key, Snapshot value, long now, long currentDuration) {
                        return expireAfterCreate(key, value, now);
                    }

                    @Override
                    public long expireAfterRead(Key key, Snapshot value, long now, long currentDuration) {
                        return currentDuration;
                    }
                }).build();
    }

    private record Key(TriggerType trigger, String eventType) {}

    private record Snapshot(long expiresAtMillis, List<CampaignConfig> configs) {
        private Snapshot {
            configs = List.copyOf(configs);
        }

        long remainingMillis() {
            return expiresAtMillis - System.currentTimeMillis();
        }
    }
}
