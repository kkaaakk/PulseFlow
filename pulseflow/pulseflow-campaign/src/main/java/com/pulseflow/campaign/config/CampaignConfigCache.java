package com.pulseflow.campaign.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.pulseflow.common.enums.TriggerType;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Slf4j
@Component
class CampaignConfigCache {
    private static final String INVALIDATION_TOPIC = "campaign:config-invalidation";

    private final RedissonClient redisson;
    private final long ttlNanos;
    private final Cache<Key, Snapshot> local;
    private final String instanceId = UUID.randomUUID().toString();
    private Integer listenerId;

    CampaignConfigCache(CampaignConfigProperties properties, RedissonClient redisson, CampaignConfigMetrics metrics) {
        this.redisson = redisson;
        ttlNanos = TimeUnit.MILLISECONDS.toNanos(properties.localTtl().toMillis());
        local = Caffeine.newBuilder()
                .maximumSize(properties.localMaxSize())
                .recordStats()
                .expireAfter(new Expiry<Key, Snapshot>() {
                    @Override
                    public long expireAfterCreate(Key key, Snapshot value, long now) {
                        return Math.max(0, value.expiresAtNanos() - now);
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
        metrics.monitor(local);
    }

    List<CampaignConfig> read(TriggerType trigger, String eventType, Supplier<List<CampaignConfig>> query) {
        Snapshot snapshot = local.get(new Key(trigger, eventType), missing -> {
            // A load racing a configuration change consumes its TTL from the start of the MySQL read.
            long expiresAtNanos = System.nanoTime() + ttlNanos;
            return new Snapshot(expiresAtNanos, query.get());
        });
        return snapshot.configs().stream().map(CampaignConfig::detached).toList();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void afterConfigChange(CampaignConfigChanged event) {
        clear();
    }

    void clear() {
        local.invalidateAll();
        try {
            topic().publish(instanceId);
        } catch (RuntimeException e) {
            log.warn("Campaign config invalidation broadcast failed. Local TTL will expire peers' entries", e);
        }
    }

    @PostConstruct
    void subscribe() {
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

    private record Key(TriggerType trigger, String eventType) {}

    private record Snapshot(long expiresAtNanos, List<CampaignConfig> configs) {
        private Snapshot {
            configs = List.copyOf(configs);
        }
    }
}
