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

    @ModelAttribute
    public void authorize(HttpServletRequest request) {
        var headers = Collections.list(request.getHeaders(McpClients.HEADER));
        var actor = clients.authenticate(headers.size() == 1 ? headers.get(0) : null);
        request.setAttribute(McpAudit.ACTOR, actor);
        access.bind(actor.operatorId());
        if ("POST".equals(request.getMethod()) && request.getQueryString() != null) throw new IllegalArgumentException();
    }

    @PostMapping("/metrics/query")
    public QueryResponse query(InputStream body) {
        return metrics.query(read(body, QueryRequest.class));
    }

    @PostMapping("/metrics/compare")
    public CompareResponse compare(InputStream body) {
        return metrics.compare(read(body, CompareRequest.class));
    }

    @PostMapping("/metrics/breakdown")
    public QueryResponse breakdown(InputStream body) {
        return metrics.breakdown(read(body, BreakdownRequest.class));
    }

    @PostMapping("/attribution/breakdown")
    public AttributionResponse attribution(InputStream body) {
        return metrics.attribution(read(body, AttributionRequest.class));
    }

    @PostMapping("/audience/preview")
    public AudienceResponse audience(InputStream body) {
        return business.externalAudience(read(body, AudienceRequest.class));
    }

    @GetMapping("/campaigns/lookup")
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
                        c.channel(), c.scheduledAt(), c.status(), c.approvalStatus(), c.revision(), c.executionStatus()))
                .toList());
    }

    @GetMapping("/campaigns/{campaignId}/performance")
    public PerformanceResponse performance(@PathVariable Long campaignId, HttpServletRequest request) {
        checkParams(request, Set.of());
        return business.performance(campaignId);
    }

    @GetMapping("/status")
    public McpCampaignService.Status status(@RequestParam McpCampaignService.ObjectType objectType,
                                             @RequestParam String objectId, HttpServletRequest request) {
        checkParams(request, Set.of("objectType", "objectId"));
        return campaigns.status(objectType, objectId);
    }

    @PostMapping("/drafts")
    public McpCampaignService.Receipt create(@RequestAttribute(McpAudit.ACTOR) McpClients.Principal actor,
                                              InputStream body, HttpServletRequest request) {
        if (!actor.write()) throw new CampaignForbiddenException("draft_write_denied");
        var receipt = campaigns.create(actor, read(body, McpCampaignService.DraftRequest.class));
        request.setAttribute(McpAudit.RECEIPT, receipt);
        return receipt;
    }

    private static void checkParams(HttpServletRequest request, Set<String> allowed) {
        request.getParameterMap().forEach((key, values) -> {
            if (!allowed.contains(key) || values.length != 1) throw new IllegalArgumentException();
        });
    }

    private static <T> T read(InputStream stream, Class<T> type) {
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
