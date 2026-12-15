package com.pulseflow.campaign.config;

import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

@Component
public class CampaignConfigMetrics {
    private final MeterRegistry registry;
    private final Timer decision;
    final Timer candidateRead;
    final Counter campaignQuery;
    final Counter joinQuery;

    public CampaignConfigMetrics(MeterRegistry registry) {
        this.registry = registry;
        decision = registry.timer("pulseflow.campaign.decision");
        candidateRead = registry.timer("pulseflow.campaign.config.read", "stage", "candidates");
        campaignQuery = queryCounter("campaigns");
        joinQuery = queryCounter("join");
    }

    public <T> T recordDecision(Supplier<T> evaluation) {
        return decision.record(evaluation);
    }

    void monitor(Cache<?, ?> cache) {
        CaffeineCacheMetrics.monitor(registry, cache, "campaign.config");
    }

    private Counter queryCounter(String statement) {
        return registry.counter("pulseflow.campaign.config.mysql.queries", "statement", statement);
    }
}
