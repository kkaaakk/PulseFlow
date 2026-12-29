package com.pulseflow.boot.web;

import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.RequestScope;

/** Bound by the HTTP adapters, never taken from model or search parameters. */
@Component
@RequestScope
@RequiredArgsConstructor
public class CampaignAccess {
    private final LocalAuthProperties auth;
    private Long operator;

    public void bind(long id) {
        if (id <= 0 || operator != null) throw new CampaignForbiddenException("invalid_scope");
        operator = id;
    }

    /** Null is reserved for an authenticated supervisor in this single-brand deployment. */
    public Long ownerFilter() {
        if (operator == null) throw new CampaignForbiddenException("missing_scope");
        var identity = auth.describe(operator);
        if (identity == null) throw new CampaignForbiddenException("invalid_scope");
        return "ADMIN".equals(identity.role()) ? null : operator;
    }

    public void check(Long creator) {
        Long owner = ownerFilter();
        if (owner != null && !owner.equals(creator)) {
            throw new CampaignResourceNotFoundException("Campaign not found");
        }
    }
}
