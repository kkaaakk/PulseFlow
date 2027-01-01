package com.pulseflow.boot.agenttools;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.pulseflow.boot.agenttools.AgentToolDtos.*;
import com.pulseflow.boot.web.CampaignAccess;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.Set;

/** No Web session or internal Agent token is accepted here. Only the explicit mappings below are exposed. */
@RestController
@RequestMapping("/external/v1/mcp")
@RequiredArgsConstructor
public class McpController {
    private static final int MAX_BYTES = 16 * 1024;
    private static final ObjectMapper JSON = JsonMapper.builder().addModule(new JavaTimeModule())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT, DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
            .build();
    private final McpClients clients;
    private final CampaignAccess access;
    private final AgentMetricService metrics;
    private final AgentToolService business;
    private final McpCampaignService campaigns;

    @Retention(RetentionPolicy.RUNTIME)
    private @interface Requires { String value(); }

    @ModelAttribute
    public void authorize(HttpServletRequest request) {
        var headers = Collections.list(request.getHeaders(McpClients.HEADER));
        var actor = clients.authenticate(headers.size() == 1 ? headers.get(0) : null);
        request.setAttribute(McpAudit.CLIENT, actor);
        clients.requireActive(actor);
        Object handler = request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
        Requires scope = handler instanceof HandlerMethod method ? method.getMethodAnnotation(Requires.class) : null;
        if (scope == null || !actor.scopes().contains(scope.value())) {
            throw new CampaignForbiddenException("missing_scope");
        }
        request.setAttribute(McpAudit.AUTHORIZED, true);
        access.bind(actor.operatorId());
        if ("POST".equals(request.getMethod()) && request.getQueryString() != null) throw new IllegalArgumentException();
    }

    @PostMapping("/metrics/query")
    @Requires(McpClients.METRICS)
    public QueryResponse query(InputStream body) {
        return metrics.query(read(body, QueryRequest.class));
    }

    @PostMapping("/metrics/compare")
    @Requires(McpClients.METRICS)
    public CompareResponse compare(InputStream body) {
        return metrics.compare(read(body, CompareRequest.class));
    }

    @PostMapping("/metrics/breakdown")
    @Requires(McpClients.METRICS)
    public QueryResponse breakdown(InputStream body) {
        return metrics.breakdown(read(body, BreakdownRequest.class));
    }

    @PostMapping("/attribution/breakdown")
    @Requires(McpClients.CAMPAIGN)
    public AttributionResponse attribution(InputStream body) {
        // review_campaign may request the Last-Touch model for one particular campaign only.
        var input = read(body, AttributionRequest.class);
        if (input.dimension() != AttributionDimension.MODEL || input.filters() == null || input.filters().size() != 1
                || input.filters().get(0) == null || input.filters().get(0).field() != FilterField.CAMPAIGN_ID
                || input.filters().get(0).operator() != Operator.EQ) throw new IllegalArgumentException();
        return metrics.attribution(input);
    }

    @PostMapping("/audience/preview")
    @Requires(McpClients.AUDIENCE)
    public AudienceResponse audience(InputStream body) {
        return business.externalAudience(read(body, AudienceRequest.class));
    }

    @GetMapping("/campaigns/lookup")
    @Requires(McpClients.CAMPAIGN)
    public LookupResponse lookup(@RequestParam(required = false) Long campaignId,
                                 @RequestParam(required = false) Long draftId,
                                 @RequestParam(required = false) String name,
                                 @RequestParam(defaultValue = "false") boolean recent,
                                 HttpServletRequest request) {
        checkParams(request, Set.of("campaignId", "draftId", "name", "recent"));
        if (name != null && !McpCampaignService.validName(name)) throw new IllegalArgumentException();
        var result = business.externalLookup(campaignId, draftId, name, recent);
        return new LookupResponse(result.metadata(), result.candidates().stream()
                .map(c -> new LookupCandidate(c.campaignId(), c.draftId(), McpCampaignService.safeName(c.name()),
                        c.channel(), c.scheduledAt(), c.status(), c.approvalStatus(), c.revision(), c.executionStatus(),
                        c.executionDeadline(), c.executionWindowState()))
                .toList());
    }

    @GetMapping("/campaigns/{campaignId}/performance")
    @Requires(McpClients.CAMPAIGN)
    public PerformanceResponse performance(@PathVariable Long campaignId, HttpServletRequest request) {
        checkParams(request, Set.of());
        return business.performance(campaignId);
    }

    @GetMapping("/status")
    @Requires(McpClients.CAMPAIGN)
    public McpCampaignService.Status status(@RequestAttribute(McpAudit.CLIENT) McpClients.Client actor,
                                             @RequestParam McpCampaignService.ObjectType objectType,
                                             @RequestParam String objectId, HttpServletRequest request) {
        checkParams(request, Set.of("objectType", "objectId"));
        return campaigns.status(actor, objectType, objectId);
    }

    @PostMapping("/drafts")
    @Requires(McpClients.DRAFT)
    public McpCampaignService.Receipt create(@RequestAttribute(McpAudit.CLIENT) McpClients.Client actor,
                                              InputStream body) {
        return campaigns.create(actor, read(body, McpCampaignService.DraftRequest.class));
    }

    private static void checkParams(HttpServletRequest request, Set<String> allowed) {
        request.getParameterMap().forEach((key, values) -> {
            if (!allowed.contains(key) || values.length != 1) throw new IllegalArgumentException();
        });
    }

    static <T> T read(InputStream stream, Class<T> type) {
        try {
            byte[] body = stream.readNBytes(MAX_BYTES + 1);
            if (body.length > MAX_BYTES) throw new IllegalArgumentException();
            T result = JSON.readValue(body, type);
            if (result == null) throw new IllegalArgumentException();
            return result;
        } catch (IOException invalid) {
            throw new IllegalArgumentException();
        }
    }
}
