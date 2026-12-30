package com.pulseflow.boot.web;

import cn.dev33.satoken.stp.StpUtil;
import com.pulseflow.campaign.draft.CampaignSession;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class LocalCampaignSession implements CampaignSession {
    private final LocalAuthProperties directory;

    @Override
    public User current() {
        Long id = StpUtil.getLoginIdAsLong();
        var operator = directory.describe(id);
        if (!directory.isLocalEnabled() || id <= 0 || operator == null
                || !(id.equals(directory.getOperatorId()) || id.equals(directory.getAdminId()))) {
            throw new CampaignForbiddenException("campaign_access_denied");
        }
        return new User(id, "ADMIN".equals(operator.role()));
    }
}
