package com.pulseflow.campaign.draft;

import com.pulseflow.campaign.exception.CampaignForbiddenException;

/** Trusted web session, separate from internal machine credentials. */
public interface CampaignSession {
    record User(Long id, boolean reviewer) {}

    User current();

    default Long operatorId() {
        User user = current();
        if (user.reviewer()) throw new CampaignForbiddenException("operator_required");
        return user.id();
    }
}
