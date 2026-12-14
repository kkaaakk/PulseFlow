package com.pulseflow.campaign.config;

import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

@Component
public class CampaignConfigMetrics {
    private final MeterRegistry registry;
    private final Tags tags;
    private final Timer decision;
    final Timer candidateRead;
    final Timer ruleRead;
    final Counter campaignQuery;
    final Counter ruleQuery;
    final Counter joinQuery;
    final Counter redisHit;
    final Counter redisMiss;
    final Counter redisError;

    public CampaignConfigMetrics(MeterRegistry registry, CampaignConfigProperties properties) {
        this.registry = registry;
        tags = Tags.of("mode", properties.configMode().name());
        decision = registry.timer("pulseflow.campaign.decision", tags);
        candidateRead = registry.timer("pulseflow.campaign.config.read", tags.and("stage", "candidates"));
        ruleRead = registry.timer("pulseflow.campaign.config.read", tags.and("stage", "rules"));
        campaignQuery = queryCounter("campaigns");
        ruleQuery = queryCounter("rules");
        joinQuery = queryCounter("join");
        redisHit = redisCounter("hit");
        redisMiss = redisCounter("miss");
        redisError = redisCounter("error");
    }

    public <T> T recordDecision(Supplier<T> evaluation) {
        return decision.record(evaluation);
    }

    void monitor(Cache<?, ?> cache) {
        CaffeineCacheMetrics.monitor(registry, cache, "campaign.config", tags);
    }

    private Counter queryCounter(String statement) {
        return registry.counter("pulseflow.campaign.config.mysql.queries", tags.and("statement", statement));
    }

    private Counter redisCounter(String result) {
        return registry.counter("pulseflow.campaign.config.redis.reads", tags.and("result", result));
    }
}
