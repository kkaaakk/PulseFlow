package com.pulseflow.boot.agenttools;

import com.pulseflow.boot.agenttools.AgentToolDtos.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Log only server-defined operation names, validated identifiers and grant state. */
@Slf4j
@ControllerAdvice(assignableTypes = {McpController.class, McpClientController.class})
public class McpAudit implements WebMvcConfigurer, HandlerInterceptor, ResponseBodyAdvice<Object> {
    static final String CLIENT = "mcp.client";
    static final String TARGET = "mcp.target";
    static final String ADMIN = "mcp.admin";
    static final String AUTHORIZED = "mcp.authorized";
    private static final String START = "mcp.start";
    private static final String QUERY = "mcp.query";
    private static final String DRAFT = "mcp.draft";
    private static final String CAMPAIGN = "mcp.campaign";
    private static final String REPLAY = "mcp.replay";

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/external/v1/mcp/**", "/api/system/mcp-clients/**")
                .order(Ordered.HIGHEST_PRECEDENCE);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        request.setAttribute(START, System.nanoTime());
        response.setHeader("Cache-Control", "no-store");
        return true;
    }

    @Override
    public boolean supports(MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) {
        return method.getContainingClass() == McpController.class;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter method, MediaType type,
                                  Class<? extends HttpMessageConverter<?>> converter,
                                  ServerHttpRequest server, ServerHttpResponse response) {
        HttpServletRequest request = ((ServletServerHttpRequest) server).getServletRequest();
        if (body instanceof QueryResponse q) request.setAttribute(QUERY, q.metadata().queryId());
        if (body instanceof CompareResponse q) request.setAttribute(QUERY, q.metadata().queryId());
        if (body instanceof AudienceResponse q) request.setAttribute(QUERY, q.metadata().queryId());
        if (body instanceof AttributionResponse q) request.setAttribute(QUERY, q.metadata().queryId());
        if (body instanceof LookupResponse q) request.setAttribute(QUERY, q.metadata().queryId());
        if (body instanceof PerformanceResponse q) {
            request.setAttribute(QUERY, q.metadata().queryId());
            request.setAttribute(CAMPAIGN, q.campaignId());
        }
        if (body instanceof McpCampaignService.Status state) {
            request.setAttribute(DRAFT, state.draftId());
            request.setAttribute(CAMPAIGN, state.campaignId());
        }
        if (body instanceof McpCampaignService.Receipt receipt) {
            request.setAttribute(DRAFT, receipt.draftId());
            request.setAttribute(CAMPAIGN, receipt.campaignId());
            request.setAttribute(REPLAY, receipt.idempotent());
        }
        return body;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        if (!(handler instanceof HandlerMethod method)) return;
        var client = (McpClients.Client) request.getAttribute(CLIENT);
        long elapsed = System.nanoTime() - (long) request.getAttribute(START);
        String traceId = request.getHeader("X-MCP-Trace-Id");
        if (!McpCampaignService.validUuid(traceId)) traceId = UUID.randomUUID().toString();
        boolean management = method.getBeanType() == McpClientController.class;
        log.info("entry={} started={} traceId={} client={} operator={} admin={} operation={} authorized={} "
                        + "status={} elapsedMs={} queryId={} draftId={} campaignId={} replay={} enabled={} scopes={} version={}",
                management ? "mcp-admin" : "mcp", Instant.now().minusNanos(elapsed), traceId,
                client == null ? request.getAttribute(TARGET) : client.id(), client == null ? null : client.operatorId(),
                request.getAttribute(ADMIN), method.getMethod().getName(),
                Boolean.TRUE.equals(request.getAttribute(AUTHORIZED)), response.getStatus(),
                TimeUnit.NANOSECONDS.toMillis(elapsed), request.getAttribute(QUERY), request.getAttribute(DRAFT),
                request.getAttribute(CAMPAIGN), request.getAttribute(REPLAY),
                management && client != null ? client.enabled() : null,
                management && client != null ? String.join(",", client.scopes()) : null,
                client == null ? null : client.version());
    }
}
