package com.pulseflow.campaign.config;

import com.pulseflow.entity.Campaign;
import org.springframework.context.ApplicationContext;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** Test harness in the cache package so a cold round can clear the production cache directly. */
public final class CampaignRead {
    private final CampaignConfigService service;
    private final CampaignConfigCache cache;

    public CampaignRead(CampaignConfigService service, ApplicationContext context) {
        this.service = service;
        this.cache = context.getBean(CampaignConfigCache.class);
    }

    public Read read(String eventType) {
        List<CampaignConfig> events = service.eventCandidates(eventType);
        List<CampaignConfig> delayed = "ADD_CART".equals(eventType) ? service.delayedCandidates(eventType) : List.of();
        List<CampaignConfig> active = new ArrayList<>(events.size());
        for (var config : events) {
            if (inActiveWindow(config.campaign())) {
                active.add(new CampaignConfig(config.campaign(), config.rules()));
            }
        }
        return new Read(events.size(), active, delayed.stream().filter(c -> inActiveWindow(c.campaign())).toList());
    }

    private static boolean inActiveWindow(Campaign campaign) {
        // DecisionEngine uses the current time, with inclusive endpoints and nullable bounds.
        LocalDateTime now = LocalDateTime.now();
        return (campaign.getStartTime() == null || !now.isBefore(campaign.getStartTime()))
                && (campaign.getEndTime() == null || !now.isAfter(campaign.getEndTime()));
    }

    public void clear() {
        cache.clear();
    }

    public record Read(int candidates, List<CampaignConfig> events, List<CampaignConfig> delayed) {}
}
