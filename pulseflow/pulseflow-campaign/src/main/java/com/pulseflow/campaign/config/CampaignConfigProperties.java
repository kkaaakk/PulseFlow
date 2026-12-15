package com.pulseflow.campaign.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("pulseflow.campaign")
public record CampaignConfigProperties(
        @DefaultValue("100") long localMaxSize,
        @DefaultValue("5s") Duration localTtl) {

    public CampaignConfigProperties {
        if (localMaxSize < 1 || localTtl.toMillis() < 1) {
            throw new IllegalArgumentException("Campaign config cache size must be positive and TTL at least 1ms");
        }
    }
}
