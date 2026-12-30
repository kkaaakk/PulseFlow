package com.pulseflow.boot.agenttools;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Only fixed handler names, credential slots and validated business references reach logs. */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class McpAudit implements WebMvcConfigurer, HandlerInterceptor {
    static final String ACTOR = "mcp.actor";
    static final String RECEIPT = "mcp.receipt";
    private static final String START = "mcp.start";

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/external/v1/mcp/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        request.setAttribute(START, System.nanoTime());
        response.setHeader("Cache-Control", "no-store");
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        if (!(handler instanceof HandlerMethod method)) return;
        var actor = (McpClients.Principal) request.getAttribute(ACTOR);
        var receipt = (McpCampaignService.Receipt) request.getAttribute(RECEIPT);
        long elapsed = System.nanoTime() - (long) request.getAttribute(START);
        String traceId = request.getHeader("X-MCP-Trace-Id");
        if (!McpCampaignService.validUuid(traceId)) traceId = UUID.randomUUID().toString();
        log.info("entry=mcp traceId={} client={} operation={} status={} elapsedMs={} draftId={} idempotent={}",
                traceId, actor == null ? "-" : actor.clientIndex(), method.getMethod().getName(),
                response.getStatus(), TimeUnit.NANOSECONDS.toMillis(elapsed),
                receipt == null ? "-" : receipt.draftId(), receipt == null ? "-" : receipt.idempotent());
    }
}
