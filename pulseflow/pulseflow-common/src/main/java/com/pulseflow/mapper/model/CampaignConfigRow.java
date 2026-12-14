package com.pulseflow.mapper.model;

import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** MyBatis parent row for grouping a campaign and its enabled rules. */
@Getter
@Setter
public class CampaignConfigRow {
    private Long id;
    private Campaign campaign;
    private List<CampaignRule> rules;
}
