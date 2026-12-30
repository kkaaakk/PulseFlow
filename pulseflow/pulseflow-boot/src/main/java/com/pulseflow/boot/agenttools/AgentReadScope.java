package com.pulseflow.boot.agenttools;

import com.pulseflow.campaign.exception.CampaignForbiddenException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.UUID;

/** Independent of the service credential. Only the authenticated gateway issues read grants. */
@Service
@RequiredArgsConstructor
public class AgentReadScope {
    public static final String HEADER = "X-PulseFlow-Read-Scope";
    private final StringRedisTemplate redis;

    public String issue(long operator) {
        String key = UUID.randomUUID().toString();
        redis.opsForValue().set("agent:read:" + key, String.valueOf(operator), Duration.ofMinutes(3));
        return key;
    }

    public long resolve(String key) {
        if (key != null && key.matches("[a-f0-9-]{36}")) {
            String value = redis.opsForValue().get("agent:read:" + key);
            if (value != null) return Long.parseLong(value);
        }
        throw new CampaignForbiddenException("read_scope_required");
    }
}
