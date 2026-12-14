package com.pulseflow.campaign.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("pulseflow.campaign")
public record CampaignConfigProperties(
        @DefaultValue("ORIGINAL") Mode configMode,
        @DefaultValue("100") long localMaxSize,
        @DefaultValue("5s") Duration localTtl,
        @DefaultValue("30s") Duration redisTtl) {

    public CampaignConfigProperties {
        if (localMaxSize < 1 || localTtl.toMillis() < 1 || redisTtl.toMillis() < 1) {
            throw new IllegalArgumentException("Campaign config cache size and TTLs must be positive (TTLs at least 1ms)");
        }
    }

    public enum Mode {
        ORIGINAL, MYSQL_JOIN, REDIS, CAFFEINE, MULTI_LEVEL;

        boolean usesLocalCache() {
            return this == CAFFEINE || this == MULTI_LEVEL;
        }

        boolean usesRedisValues() {
            return this == REDIS || this == MULTI_LEVEL;
        }
    }
}
