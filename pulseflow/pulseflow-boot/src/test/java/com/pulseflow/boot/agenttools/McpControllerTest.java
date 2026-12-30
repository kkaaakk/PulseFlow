package com.pulseflow.boot.agenttools;

import com.pulseflow.boot.web.CampaignAccess;
import com.pulseflow.boot.web.LocalAuthProperties;
import com.pulseflow.campaign.draft.CampaignDraft;
import com.pulseflow.campaign.draft.CampaignDraftMapper;
import com.pulseflow.campaign.draft.CampaignDraftService;
import com.pulseflow.campaign.exception.CampaignResourceNotFoundException;
import com.pulseflow.entity.Campaign;
import com.pulseflow.mapper.CampaignExecutionMapper;
import com.pulseflow.mapper.CampaignMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class McpControllerTest {
    private static final String API = "/external/v1/mcp";
    private static final String HEADER = "X-MCP-Token";
    private static final String TOKEN = UUID.randomUUID().toString();
    private static final String REQUEST = UUID.randomUUID().toString();
    private final LocalAuthProperties directory = new LocalAuthProperties();
    private final McpClients clients = new McpClients(directory);
    private final CampaignAccess access = new CampaignAccess(directory);
    private final CampaignDraftService drafts = mock(CampaignDraftService.class);
    private final CampaignDraftMapper mapper = mock(CampaignDraftMapper.class);
    private final CampaignMapper campaigns = mock(CampaignMapper.class);
    private final CampaignExecutionMapper executions = mock(CampaignExecutionMapper.class);
    private final AgentMetricService metrics = mock(AgentMetricService.class);
    private final McpCampaignService service = new McpCampaignService(drafts, mapper, campaigns, executions, access);

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new McpController(clients, access, metrics,
                        mock(AgentToolService.class), service))
                .setControllerAdvice(new AgentToolExceptionHandler())
                .addInterceptors(new McpAudit()).build();
    }

    private McpClients.Client client(boolean write) {
        var client = new McpClients.Client();
        client.setToken(TOKEN);
        client.setOperatorId(1024L);
        client.setWrite(write);
        clients.setClients(List.of(client));
        return client;
    }

    @Test
    void envBindsOperatorAndDefaultsToReadOnly() {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment",
                Map.of("PULSEFLOW_MCP_CLIENTS_0_TOKEN", TOKEN, "PULSEFLOW_MCP_CLIENTS_0_OPERATORID", "1024")));
        Binder.get(env).bind("pulseflow.mcp", Bindable.ofInstance(clients));
        var actor = clients.authenticate(TOKEN);
        assertThat(actor.operatorId()).isEqualTo(1024L);
        assertThat(actor.write()).isFalse();
    }

    @Test
    void disabledExpiredAdminDuplicateAndRotatedKeysFailClosed() {
        assertThatThrownBy(() -> clients.authenticate(TOKEN)).isInstanceOf(AgentGatewayException.class);
        var client = client(true);
        client.setEnabled(false);
        assertThatThrownBy(() -> clients.authenticate(TOKEN)).isInstanceOf(AgentGatewayException.class);
        client.setEnabled(true);
        client.setExpiresAt(Instant.EPOCH);
        assertThatThrownBy(() -> clients.authenticate(TOKEN)).isInstanceOf(AgentGatewayException.class);
        client.setExpiresAt(null);
        client.setOperatorId(1L);
        assertThatThrownBy(() -> clients.authenticate(TOKEN)).isInstanceOf(AgentGatewayException.class);
        client.setOperatorId(1025L);
        assertThat(clients.authenticate(TOKEN).write()).isFalse();
        clients.setClients(List.of(client, client));
        assertThatThrownBy(() -> clients.authenticate(TOKEN)).isInstanceOf(AgentGatewayException.class);
        client(true).setToken(UUID.randomUUID().toString());
        assertThatThrownBy(() -> clients.authenticate(TOKEN)).isInstanceOf(AgentGatewayException.class);
    }

    @Test
    void webAndInternalHeadersCannotReplaceCredential() throws Exception {
        client(true);
        mvc().perform(post(API + "/metrics/query").header("X-PulseFlow-Agent-Token", TOKEN)
                        .header("token", TOKEN).content("{}"))
                .andExpect(status().isUnauthorized()).andExpect(content().json("{\"error\":\"unauthorized\"}", true));
        mvc().perform(post(API + "/drafts").header(HEADER, TOKEN, TOKEN).content("{}"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(metrics, drafts);
    }

    @Test
    void readOnlyCannotCreate() throws Exception {
        client(false);
        mvc().perform(post(API + "/drafts").header(HEADER, TOKEN).content("{}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(drafts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"operatorId\":1}", "{\"approvalStatus\":\"APPROVED\"}",
            "{\"dsl\":{\"createdBy\":123}}", "{\"dsl\":{\"estimatedCount\":100}}",
            "{\"requestId\":\"x\",\"requestId\":\"y\"}", "{}{}", "{\"dsl\":{\"audience\":{\"userId\":\"secret\"}}}"})
    void rejectsExtraAndAmbiguousFields(String json) throws Exception {
        client(true);
        mvc().perform(post(API + "/drafts").header(HEADER, TOKEN).content(json))
                .andExpect(status().isBadRequest()).andExpect(content().json("{\"error\":\"invalid_tool_request\"}", true));
        verifyNoInteractions(drafts);
    }

    @Test
    void readScopeBoundBeforeMetricQuery() throws Exception {
        client(false);
        mvc().perform(post(API + "/metrics/query").header(HEADER, TOKEN)
                        .content("""
                                {"metric":"SENT","timeRange":{"fromInclusive":"2026-01-01T00:00:00+08:00",
                                  "toExclusive":"2026-01-02T00:00:00+08:00"}}
                                """))
                .andExpect(status().isOk());
        verify(metrics).query(any());
        assertThat(access.ownerFilter()).isEqualTo(1024);
    }

    @ParameterizedTest
    @ValueSource(strings = {"用户姓名", "住 址", "收货地址", "收件人"})
    void hidesPersonalLabels(String name) {
        assertThat(McpCampaignService.safeName(name)).isEqualTo("名称已隐藏");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void writeUsesConfiguredOperatorAndReplaySurvivesFailedRefresh(boolean replay) throws Exception {
        client(true);
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        var draft = CampaignDraft.builder().id(72L).rootId(72L).revision(1).validationStatus("VALIDATED")
                .estimatedAudienceCount(replay ? null : 42L).profileDataVersion(replay ? null : "window-20261230-1200")
                .previewAt(replay ? null : now).build();
        when(drafts.createDraftResult(eq("mcp:" + REQUEST), eq(1024L), any()))
                .thenReturn(new CampaignDraftService.DraftWriteResult(draft, replay));
        String body = """
                {"requestId":"%s","dsl":{"schemaVersion":1,"campaignName":"澄露护肤·召回","channel":"IN_APP",
                  "objective":"RETENTION","messageContent":"欢迎回到澄露护肤，探索适合你的日常护理方案。",
                  "audience":{"logic":"AND","conditions":[{"field":"activeDays7d","operator":"GTE","value":2,"valueType":"INTEGER"}]},
                  "schedule":{"type":"ONCE","timezone":"Asia/Shanghai","sendAt":"%s+08:00"},
                  "frequencyCap":{"maxTimes":1,"windowHours":24},"promotionFacts":[]}}
                """.formatted(REQUEST, now.plusDays(1).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")));
        mvc().perform(post(API + "/drafts").header(HEADER, TOKEN).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.draftId").value(72))
                .andExpect(jsonPath("$.idempotent").value(replay))
                .andExpect(replay ? jsonPath("$.estimatedAudienceCount").doesNotExist()
                        : jsonPath("$.estimatedAudienceCount").value(42))
                .andExpect(jsonPath("$.operatorId").doesNotExist()).andExpect(jsonPath("$.campaignId").doesNotExist());
        verifyNoInteractions(campaigns, executions);
    }

    @Test
    void statusFollowsOwnershipAndLatestRevisionAndWithholdsFreeText() {
        access.bind(1024L);
        var first = CampaignDraft.builder().id(7L).operatorId(1024L).rootId(7L).revision(1)
                .confirmedCampaignId(21L).validationStatus("CONFIRMED").build();
        when(mapper.byRequest("mcp:" + REQUEST)).thenReturn(first);
        when(mapper.findLatest(7L)).thenReturn(CampaignDraft.builder().id(8L).operatorId(1024L).build());
        var old = Campaign.builder().id(21L).sourceDraftId(7L).createdBy(1024L).approvalStatus("REJECTED")
                .status("CANCELLED").reviewReason("sensitive").name("operator@example.org").build();
        when(campaigns.selectById(21L)).thenReturn(old);
        var state = service.status(McpCampaignService.ObjectType.REQUEST, REQUEST);
        assertThat(state.latest()).isFalse();
        assertThat(state.latestDraftId()).isEqualTo(8);
        assertThat(state.campaignStatus()).isEqualTo("CANCELLED");
        assertThat(state.reviewReason()).isEqualTo("REASON_WITHHELD");
        assertThat(state.name()).isEqualTo("名称已隐藏");
        old.setCreatedBy(2048L);
        assertThatThrownBy(() -> service.status(McpCampaignService.ObjectType.REQUEST, REQUEST))
                .isInstanceOf(CampaignResourceNotFoundException.class);
    }

    @Test
    void otherOwnersDraftIsInvisible() throws Exception {
        client(true);
        when(mapper.selectById(7L)).thenReturn(CampaignDraft.builder().id(7L).operatorId(2048L).build());
        mvc().perform(get(API + "/status?objectType=DRAFT&objectId=7").header(HEADER, TOKEN))
                .andExpect(status().isNotFound());
        verifyNoInteractions(campaigns, executions);
    }
}
