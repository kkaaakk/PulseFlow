package com.pulseflow.boot;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulseflow.boot.agenttools.AgentReadScope;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.job.handler.CampaignSelectionJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Real HTTP -> draft revisions -> human approval -> scheduler -> Kafka -> simulated IN_APP channel.
 * Only the external XXL executor is disabled; MySQL, Redis, Kafka and security filters are real.
 */
@EnabledIfEnvironmentVariable(named = "PULSEFLOW_TEST_DOCKER", matches = "true")
@Testcontainers
@DirtiesContext
@SpringBootTest(classes = PulseFlowApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"pulseflow.agent.internal-token=" + CampaignApprovalFlowIT.AGENT_TOKEN,
                "pulseflow.auth.admin-password=" + CampaignApprovalFlowIT.ADMIN_PASSWORD,
                "logging.level.com.pulseflow=INFO", "otel.sdk.disabled=true"})
class CampaignApprovalFlowIT {
    static final String AGENT_TOKEN = "integration-test-agent-token";
    static final String ADMIN_PASSWORD = "integration-admin-password-for-approval-flow";
    static final String OPERATOR_PASSWORD = "pulseflow-local";
    static final String REMINDER = "澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。";
    static final String CLIENTS = "/api/system/mcp-clients";
    static final AtomicLong IDS = new AtomicLong(700_000);

    static {
        // Verify application startup aligns a UTC host with the Shanghai schedule and windows.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("pulseflow_approval_flow").withUsername("test").withPassword("test");
    @Container static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.7.0");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);

    @DynamicPropertySource static void dependencies(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> MYSQL.getJdbcUrl() + "?serverTimezone=Asia/Shanghai");
        r.add("spring.datasource.username", MYSQL::getUsername);
        r.add("spring.datasource.password", MYSQL::getPassword);
        r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        r.add("spring.redis.host", REDIS::getHost);
        r.add("spring.redis.port", () -> REDIS.getMappedPort(6379));
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired CampaignSelectionJob selection;
    @Autowired AgentReadScope readScopes;

    // ---------- fixtures ----------

    private static HttpHeaders auth(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.set("token", token);
        return headers;
    }

    private String login(long operatorId, String password) {
        ResponseEntity<JsonNode> response = http.exchange("/api/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("operatorId", operatorId, "password", password), auth(null)), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("code").asInt()).isEqualTo(200);
        return response.getBody().path("data").path("tokenValue").asText();
    }

    private ResponseEntity<JsonNode> call(HttpMethod method, String path, String token, Object body) {
        return http.exchange(path, method, new HttpEntity<>(body, auth(token)), JsonNode.class);
    }

    private JsonNode okData(ResponseEntity<JsonNode> response, HttpStatus expected) {
        assertThat(response.getStatusCode()).as(String.valueOf(response.getBody())).isEqualTo(expected);
        assertThat(response.getBody().path("code").asInt()).isEqualTo(200);
        return response.getBody().path("data");
    }

    /** Insert a synthetic account with fresh window metrics valid for today. */
    private long seedUser(int activeDays, int paidOrders, int status) {
        long userId = IDS.addAndGet(1);
        jdbc.update("INSERT INTO user_profile(user_id,status) VALUES (?,?)", userId, status);
        BehaviorWindow window = new BehaviorWindow(LocalDate.now());
        LocalDateTime calculatedAt = LocalDateTime.now().withNano(0);
        if (status == 1) {
            String sql = "INSERT INTO user_behavior_summary(user_id,metric_type,metric_value,calculated_at,"
                    + "window_start,window_end) VALUES (?,?,?,?,?,?)";
            jdbc.update(sql, userId, BehaviorWindow.ACTIVE_DAYS, activeDays, calculatedAt,
                    window.activityStart(), window.endExclusive());
            jdbc.update(sql, userId, BehaviorWindow.ORDER_COUNT, paidOrders, calculatedAt,
                    window.purchaseStart(), window.endExclusive());
            jdbc.update(sql, userId, BehaviorWindow.SPEND, 0, calculatedAt,
                    window.purchaseStart(), window.endExclusive());
        }
        return userId;
    }

    private Map<String, Object> dsl(String name, String sendAt) {
        Map<String, Object> condition1 = new LinkedHashMap<>();
        condition1.put("field", "activeDays7d");
        condition1.put("operator", "GTE");
        condition1.put("value", 2);
        condition1.put("valueType", "INTEGER");
        Map<String, Object> condition2 = new LinkedHashMap<>();
        condition2.put("field", "orderCount30d");
        condition2.put("operator", "EQ");
        condition2.put("value", 0);
        condition2.put("valueType", "INTEGER");
        Map<String, Object> audience = new LinkedHashMap<>();
        audience.put("logic", "AND");
        audience.put("conditions", java.util.List.of(condition1, condition2));
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("type", "ONCE");
        schedule.put("sendAt", sendAt);
        schedule.put("timezone", "Asia/Shanghai");
        Map<String, Object> frequencyCap = new LinkedHashMap<>();
        frequencyCap.put("maxTimes", 1);
        frequencyCap.put("windowHours", 24);
        Map<String, Object> dsl = new LinkedHashMap<>();
        dsl.put("schemaVersion", 1);
        dsl.put("campaignName", name);
        dsl.put("objective", "RETENTION");
        dsl.put("audience", audience);
        dsl.put("messageContent", REMINDER);
        dsl.put("channel", "IN_APP");
        dsl.put("schedule", schedule);
        dsl.put("frequencyCap", frequencyCap);
        dsl.put("promotionFacts", java.util.List.of());
        return dsl;
    }

    private String newRequestId() {
        return "it-" + UUID.randomUUID();
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    // ---------- flows ----------

    @Test
    void fullApprovalRevisionSupersessionAndScheduledDeliveryFlow() throws Exception {
        assertThat(ZoneId.systemDefault()).isEqualTo(ZoneId.of("Asia/Shanghai"));
        seedUser(2, 0, 1);
        seedUser(2, 0, 1);
        seedUser(3, 0, 1);
        seedUser(5, 1, 1);  // has paid order -> excluded from preview and task creation
        seedUser(5, 0, 0);  // disabled -> excluded
        long newlyPaid = seedUser(5, 0, 1);
        LocalDateTime paidAt = LocalDateTime.now().minusMinutes(1).withNano(0);
        jdbc.update("INSERT INTO user_event(event_id,user_id,event_type,event_time,received_at,effective_event_time) "
                        + "VALUES (?,?,'ORDER_PAID',?,?,?)", newRequestId(), newlyPaid, paidAt, paidAt, paidAt);

        String operator = login(1024L, OPERATOR_PASSWORD);
        String admin = login(1L, ADMIN_PASSWORD);
        OffsetDateTime sendAt = OffsetDateTime.now(ZoneId.of("Asia/Shanghai")).plusSeconds(15).withNano(0);
        String sendAtText = sendAt.toString();

        // 1. Create draft root; replay is idempotent, conflicting replay is rejected.
        String createRequest = newRequestId();
        JsonNode first = okData(call(HttpMethod.POST, "/api/campaign-drafts", operator,
                Map.of("requestId", createRequest, "dsl", dsl("澄露护肤定时召回", sendAtText))), HttpStatus.OK);
        long draft1 = first.path("draftId").asLong();
        assertThat(first.path("rootId").asLong()).isEqualTo(draft1);
        assertThat(first.path("revision").asInt()).isEqualTo(1);
        assertThat(first.path("estimatedAudienceCount").asLong()).isEqualTo(3L);
        assertThat(first.path("dataVersion").asText()).startsWith("window-");
        assertThat(first.path("previewAt").isNull()).isFalse();
        assertThat(first.path("approvalStatus").isNull()).isTrue();
        assertThat(first.path("own").asBoolean()).isTrue();

        long replay = okData(call(HttpMethod.POST, "/api/campaign-drafts", operator,
                Map.of("requestId", createRequest, "dsl", dsl("澄露护肤定时召回", sendAtText))), HttpStatus.OK)
                .path("draftId").asLong();
        assertThat(replay).isEqualTo(draft1);
        assertThat(call(HttpMethod.POST, "/api/campaign-drafts", operator,
                Map.of("requestId", createRequest, "dsl", dsl("另一个名称", sendAtText)))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // 2. Edit creates an immutable revision under the same root.
        JsonNode second = okData(call(HttpMethod.PUT, "/api/campaign-drafts/" + draft1, operator,
                Map.of("requestId", newRequestId(), "dsl", dsl("澄露护肤定时召回 v2", sendAtText))), HttpStatus.OK);
        long draft2 = second.path("draftId").asLong();
        assertThat(draft2).isNotEqualTo(draft1);
        assertThat(second.path("rootId").asLong()).isEqualTo(draft1);
        assertThat(second.path("revision").asInt()).isEqualTo(2);
        assertThat(okData(call(HttpMethod.GET, "/api/campaign-drafts/" + draft1, operator, null), HttpStatus.OK)
                .path("current").asBoolean()).isFalse();

        // 3. Submitting the same revision twice is idempotent.
        String submitPath = "/api/campaign-drafts/" + draft2 + "/confirm";
        var concurrentSubmit = CompletableFuture.supplyAsync(
                () -> okData(call(HttpMethod.POST, submitPath, operator, null), HttpStatus.OK));
        JsonNode submit = okData(call(HttpMethod.POST, submitPath, operator, null), HttpStatus.OK);
        JsonNode replaySubmit = concurrentSubmit.get(10, TimeUnit.SECONDS);
        long campaign1 = submit.path("campaignId").asLong();
        assertThat(replaySubmit.path("campaignId").asLong()).isEqualTo(campaign1);
        assertThat(replaySubmit.path("idempotent").asBoolean()).isNotEqualTo(submit.path("idempotent").asBoolean());
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id=?", String.class, campaign1))
                .isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("SELECT approval_status FROM campaign WHERE id=?", String.class, campaign1))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT business_version FROM campaign WHERE id=?", Integer.class, campaign1))
                .isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM campaign_execution WHERE campaign_id=?", campaign1)).isZero();

        // 4. Operators cannot approve or even see unpublished operator drafts as reviewer.
        assertThat(call(HttpMethod.POST, "/api/campaigns/" + campaign1 + "/decision", operator,
                Map.of("revision", 2, "approve", true, "reason", "self")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        JsonNode adminQueue = okData(call(HttpMethod.GET, "/api/campaign-drafts", admin, null), HttpStatus.OK);
        boolean pendingVisible = false;
        for (JsonNode item : adminQueue) {
            if (item.path("draftId").asLong() == draft2) {
                pendingVisible = true;
                assertThat(item.path("approvalStatus").asText()).isEqualTo("PENDING");
                assertThat(item.path("campaignStatus").asText()).isEqualTo("DRAFT");
            }
        }
        assertThat(pendingVisible).isTrue();

        // 5. Stale revision and blank rejection reason are rejected; correct approval activates exactly that version.
        assertThat(call(HttpMethod.POST, "/api/campaigns/" + campaign1 + "/decision", admin,
                Map.of("revision", 1, "approve", true, "reason", "stale")).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(call(HttpMethod.POST, "/api/campaigns/" + campaign1 + "/decision", admin,
                Map.of("revision", 2, "approve", false, "reason", " ")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode approved = okData(call(HttpMethod.POST, "/api/campaigns/" + campaign1 + "/decision", admin,
                Map.of("revision", 2, "approve", true, "reason", "核对通过")), HttpStatus.OK);
        assertThat(approved.path("approvalStatus").asText()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id=?", String.class, campaign1))
                .isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT approved_version FROM campaign WHERE id=?", Integer.class, campaign1))
                .isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM campaign WHERE id=? AND reviewed_by=1 AND reviewed_at IS NOT NULL",
                campaign1)).isEqualTo(1);

        // 6. Editing the approved draft creates revision 3 and invalidates the old campaign authorization.
        JsonNode third = okData(call(HttpMethod.PUT, "/api/campaign-drafts/" + draft2, operator,
                Map.of("requestId", newRequestId(), "dsl", dsl("澄露护肤定时召回 v3", sendAtText))), HttpStatus.OK);
        long draft3 = third.path("draftId").asLong();
        assertThat(third.path("revision").asInt()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id=?", String.class, campaign1))
                .isEqualTo("CANCELLED");
        // Old approval cannot be replayed: the superseded campaign is cancelled and closed for decisions.
        assertThat(call(HttpMethod.POST, "/api/campaigns/" + campaign1 + "/decision", admin,
                Map.of("revision", 2, "approve", true, "reason", "reuse")).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        // Approve before re-submitting the new revision is not possible (no campaign yet).
        long campaign2 = okData(call(HttpMethod.POST, "/api/campaign-drafts/" + draft3 + "/confirm", operator, null),
                HttpStatus.OK).path("campaignId").asLong();
        assertThat(campaign2).isNotEqualTo(campaign1);
        okData(call(HttpMethod.POST, "/api/campaigns/" + campaign2 + "/decision", admin,
                Map.of("revision", 3, "approve", true, "reason", "复核通过")), HttpStatus.OK);

        // 7. Wait until the approved execution time, then run the real scheduler and Kafka delivery path.
        LocalDateTime due = sendAt.toLocalDateTime();
        while (LocalDateTime.now().isBefore(due.plusSeconds(1))) {
            Thread.sleep(200);
        }
        selection.execute();
        await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(500)).untilAsserted(() ->
                assertThat(count("SELECT COUNT(*) FROM in_app_message WHERE campaign_id=?", campaign2)).isEqualTo(3));
        assertThat(count("SELECT COUNT(*) FROM delivery_task WHERE campaign_id=?", campaign1)).isZero();
        assertThat(count("SELECT COUNT(*) FROM delivery_task WHERE campaign_id=? AND status='SENT' AND sent_at IS NOT NULL",
                campaign2)).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM campaign_execution WHERE campaign_id=? AND status='DONE'", campaign2))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM in_app_message WHERE campaign_id=? AND content=?", campaign2, REMINDER))
                .isEqualTo(3);

        // 8. Read-only agent performance now exposes estimate, approval and execution context; PROVISIONAL.
        HttpHeaders agentHeaders = auth(null);
        agentHeaders.set("X-PulseFlow-Agent-Token", AGENT_TOKEN);
        agentHeaders.set(AgentReadScope.HEADER, readScopes.issue(1L));
        ResponseEntity<JsonNode> performanceResponse = http.exchange(
                "/internal/v1/agent-tools/campaigns/" + campaign2 + "/performance", HttpMethod.GET,
                new HttpEntity<>(agentHeaders), JsonNode.class);
        assertThat(performanceResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode performance = performanceResponse.getBody();
        assertThat(performance.path("sentCount").asLong()).isEqualTo(3L);
        assertThat(performance.path("deliveredCount").asLong()).isEqualTo(3L);
        assertThat(performance.path("clickedCount").asLong()).isZero();
        assertThat(performance.path("convertedCount").asLong()).isZero();
        assertThat(performance.path("estimatedAudienceCount").asLong()).isEqualTo(3L);
        assertThat(performance.path("taskCount").asLong()).isEqualTo(3L);
        assertThat(performance.path("approvalStatus").asText()).isEqualTo("APPROVED");
        assertThat(performance.path("executionStatus").asText()).isEqualTo("DONE");
        assertThat(performance.path("maturity").asText()).isEqualTo("PROVISIONAL");
        ResponseEntity<JsonNode> recent = http.exchange("/internal/v1/agent-tools/campaigns/lookup?recent=true",
                HttpMethod.GET, new HttpEntity<>(agentHeaders), JsonNode.class);
        assertThat(recent.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(recent.getBody().path("candidates")).anyMatch(item -> item.path("campaignId").asLong() == campaign2)
                .noneMatch(item -> item.path("campaignId").asLong() == campaign1);
        ResponseEntity<JsonNode> differentCase = http.exchange(
                "/internal/v1/agent-tools/campaigns/lookup?name={name}", HttpMethod.GET,
                new HttpEntity<>(agentHeaders), JsonNode.class, "澄露护肤定时召回 V3");
        assertThat(differentCase.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(differentCase.getBody().path("candidates").size()).isZero();

        // 9. Operator web query sees own campaign metrics from the same calculator.
        JsonNode page = okData(call(HttpMethod.GET, "/api/campaigns?page=1&pageSize=20", operator, null), HttpStatus.OK);
        boolean found = false;
        for (JsonNode item : page.path("items")) {
            if (item.path("id").asLong() == campaign2) {
                found = true;
                assertThat(item.path("sent").asLong()).isEqualTo(3L);
                assertThat(item.path("delivered").asLong()).isEqualTo(3L);
                assertThat(item.path("clickRate").decimalValue()).isEqualByComparingTo("0");
            }
        }
        assertThat(found).isTrue();

        verifyMcpIsolationAndReplay(admin, draft3, campaign2);
    }

    private void verifyMcpIsolationAndReplay(String admin, long approvedDraft, long approvedCampaign) throws Exception {
        var firstClient = issue(admin, "召回一", "draft:write", "campaign:read");
        String mcpToken = firstClient.path("token").asText();
        HttpHeaders mixed = auth(admin);
        mixed.set(HttpHeaders.COOKIE, "token=" + admin);
        mixed.set("X-MCP-Token", mcpToken);
        assertThat(http.exchange("/api/campaigns/" + approvedCampaign + "/decision", HttpMethod.POST,
                new HttpEntity<>(Map.of("revision", 3, "approve", true, "reason", "复核通过"), mixed),
                JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        String route = "/external/v1/mcp/drafts";
        HttpHeaders headers = auth(null);
        headers.set("X-MCP-Token", mcpToken);
        String requestId = UUID.randomUUID().toString();
        String time = OffsetDateTime.now(ZoneId.of("Asia/Shanghai")).plusDays(1).format(java.time.format.DateTimeFormatter
                .ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX"));
        var plan = dsl("合成召回", time);
        long before = count("SELECT COUNT(*) FROM campaign_ai_draft");
        long tasks = count("SELECT COUNT(*) FROM delivery_task");
        var forbidden = Map.of("requestId", requestId, "dsl", plan, "draftId", approvedDraft, "expectedRevision", 3);
        assertThat(http.postForEntity(route, new HttpEntity<>(forbidden, headers), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        var denied = dsl("未核准", time);
        denied.put("messageContent", "未核准文案");
        assertThat(http.postForEntity(route, new HttpEntity<>(Map.of("requestId", requestId, "dsl", denied), headers),
                JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT COUNT(*) FROM campaign_ai_draft")).isEqualTo(before);

        var request = new HttpEntity<>(Map.of("requestId", requestId, "dsl", plan), headers);
        var concurrent = CompletableFuture.supplyAsync(() -> http.postForEntity(route, request, JsonNode.class));
        var one = http.postForEntity(route, request, JsonNode.class);
        var two = concurrent.get(15, TimeUnit.SECONDS);
        assertThat(one.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(two.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(one.getBody().path("draftId")).isEqualTo(two.getBody().path("draftId"));
        assertThat(one.getBody().path("idempotent")).isNotEqualTo(two.getBody().path("idempotent"));
        assertThat(count("SELECT COUNT(*) FROM campaign_ai_draft")).isEqualTo(before + 1);
        assertThat(count("SELECT COUNT(*) FROM delivery_task")).isEqualTo(tasks);
        long draftId = one.getBody().path("draftId").asLong();
        String lookup = "/external/v1/mcp/status?objectType=REQUEST&objectId=" + requestId;
        assertThat(http.exchange(lookup, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class)
                .getBody().path("draftId").asLong()).isEqualTo(draftId);

        // Same UUID issued by a different client is a separate business intent.
        var second = issue(admin, "召回二", "draft:write", "campaign:read");
        var other = auth(null);
        other.set("X-MCP-Token", second.path("token").asText());
        assertThat(http.exchange(lookup, HttpMethod.GET, new HttpEntity<>(other), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        var independent = http.postForEntity(route, new HttpEntity<>(request.getBody(), other), JsonNode.class);
        assertThat(independent.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(independent.getBody().path("draftId").asLong()).isNotEqualTo(draftId);
        var stale = Map.of("requestId", UUID.randomUUID().toString(), "dsl", plan, "draftId", draftId, "expectedRevision", 2);
        assertThat(http.postForEntity(route, new HttpEntity<>(stale, headers), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        var settings = grant("召回一", "campaign:read");
        settings.put("version", 1);
        var clientPath = CLIENTS + "/" + firstClient.path("client").path("id").asLong();
        okData(call(HttpMethod.PUT, clientPath, admin, settings), HttpStatus.OK);
        assertThat(http.postForEntity(route, request, JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count("SELECT COUNT(*) FROM campaign_ai_draft")).isEqualTo(before + 2);
        assertThat(count("SELECT COUNT(*) FROM delivery_task")).isEqualTo(tasks);
    }

    private Map<String, Object> grant(String name, String... scopes) {
        Map<String, Object> grant = new LinkedHashMap<>();
        grant.put("clientName", name);
        grant.put("operatorId", 1024L);
        grant.put("scopes", scopes);
        grant.put("enabled", true);
        return grant;
    }

    private JsonNode issue(String admin, String name, String... scopes) {
        var result = call(HttpMethod.POST, CLIENTS, admin, grant(name, scopes));
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(result.getHeaders().getCacheControl()).contains("no-store");
        return result.getBody().path("data");
    }

    private HttpStatusCode readMcp(String token) {
        var headers = auth(null);
        if (token != null) headers.set("X-MCP-Token", token);
        return http.exchange("/external/v1/mcp/campaigns/lookup?recent=true", HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class).getStatusCode();
    }

    @Test
    void invalidWebScheduleKeepsDraftStatusReadableThroughMcp() {
        String operator = login(1024L, OPERATOR_PASSWORD);
        String admin = login(1L, ADMIN_PASSWORD);
        var draft = okData(call(HttpMethod.POST, "/api/campaign-drafts", operator,
                Map.of("requestId", newRequestId(), "dsl", dsl("合成无效时间草稿", "时间待定"))), HttpStatus.OK);
        long draftId = draft.path("draftId").asLong();
        HttpHeaders headers = auth(null);
        headers.set("X-MCP-Token", issue(admin, "无效草稿查询", "campaign:read").path("token").asText());

        var response = http.exchange("/external/v1/mcp/status?objectType=DRAFT&objectId=" + draftId,
                HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var status = response.getBody();
        assertThat(status.path("draftId").asLong()).isEqualTo(draftId);
        assertThat(status.path("revision").asInt()).isEqualTo(1);
        assertThat(status.path("draftStatus").asText()).isEqualTo("INVALID");
        assertThat(status.path("scheduledAt").isNull()).isTrue();
    }

    @Test
    void clientLifecycleUsesLiveDatabaseScopesAndNeverExposesStoredSecrets() {
        var admin = login(1L, ADMIN_PASSWORD);
        var operator = login(1024L, OPERATOR_PASSWORD);
        var settings = grant("权限验证", "metrics:read");
        assertThat(call(HttpMethod.GET, CLIENTS, operator, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(call(HttpMethod.POST, CLIENTS, operator, settings).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(call(HttpMethod.POST, CLIENTS, admin, grant("未知", "all")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var invalid = grant("无效身份", "campaign:read");
        invalid.put("operatorId", 1);
        assertThat(call(HttpMethod.POST, CLIENTS, admin, invalid).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        invalid.put("operatorId", 1025);
        assertThat(call(HttpMethod.POST, CLIENTS, admin, invalid).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var created = issue(admin, "权限验证", "metrics:read");
        long id = created.path("client").path("id").asLong();
        var path = CLIENTS + "/" + id;
        String token = created.path("token").asText();
        assertThat(token.matches("[0-9a-f]{64}")).isTrue();
        assertThat(count("SELECT COUNT(*) FROM mcp_client WHERE id=? AND token_hash=SHA2(?,256)", id, token)).isOne();
        var list = okData(call(HttpMethod.GET, CLIENTS, admin, null), HttpStatus.OK).toString();
        assertThat(list.contains(token) || list.contains("token") || list.contains("hash")).isFalse();
        assertThat(readMcp(null)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(readMcp("b".repeat(64))).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(readMcp(token)).isEqualTo(HttpStatus.FORBIDDEN);
        settings.put("version", 1);
        settings.put("scopes", java.util.List.of("campaign:read"));
        assertThat(call(HttpMethod.PUT, path, operator, settings).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        okData(call(HttpMethod.PUT, path, admin, settings), HttpStatus.OK);
        assertThat(readMcp(token)).isEqualTo(HttpStatus.OK);
        assertThat(call(HttpMethod.PUT, path, admin, settings).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        var rotation = Map.of("version", 2);
        assertThat(call(HttpMethod.POST, path + "/rotate", operator, rotation).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var rotated = call(HttpMethod.POST, path + "/rotate", admin, rotation);
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        var fresh = rotated.getBody().path("data").path("token").asText();
        assertThat(readMcp(token)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(readMcp(fresh)).isEqualTo(HttpStatus.OK);
        settings.put("version", 3);
        settings.put("enabled", false);
        okData(call(HttpMethod.PUT, path, admin, settings), HttpStatus.OK);
        assertThat(readMcp(fresh)).isEqualTo(HttpStatus.UNAUTHORIZED);
        settings.put("version", 4);
        settings.put("enabled", true);
        settings.put("expiresAt", "2001-01-01T00:00:00+08:00");
        okData(call(HttpMethod.PUT, path, admin, settings), HttpStatus.OK);
        assertThat(readMcp(fresh)).isEqualTo(HttpStatus.UNAUTHORIZED);
        jdbc.update("UPDATE mcp_client SET expires_at=NULL,operator_id=1025 WHERE id=?", id);
        assertThat(readMcp(fresh)).isEqualTo(HttpStatus.UNAUTHORIZED);
        jdbc.update("UPDATE mcp_client SET operator_id=1024,scopes='campaign:read,unknown' WHERE id=?", id);
        assertThat(readMcp(fresh)).isEqualTo(HttpStatus.UNAUTHORIZED);
        var healthy = issue(admin, "独立客户端", "campaign:read");
        var rows = okData(call(HttpMethod.GET, CLIENTS, admin, null), HttpStatus.OK).path("clients");
        assertThat(rows).anyMatch(row -> row.path("id").asLong() == id
                && !row.path("enabled").asBoolean() && row.path("scopes").isEmpty());
        assertThat(rows).anyMatch(row -> row.path("id").equals(healthy.path("client").path("id"))
                && row.path("enabled").asBoolean());
        assertThat(readMcp(healthy.path("token").asText())).isEqualTo(HttpStatus.OK);
        jdbc.update("UPDATE mcp_client SET scopes='' WHERE id=?", id);
        assertThat(readMcp(fresh)).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void rejectedRevisionCannotExecuteOrBeApprovedAgain() throws Exception {
        seedUser(2, 0, 1);
        seedUser(2, 0, 1);
        String operator = login(1024L, OPERATOR_PASSWORD);
        String admin = login(1L, ADMIN_PASSWORD);
        OffsetDateTime sendAt = OffsetDateTime.now(ZoneId.of("Asia/Shanghai")).plusSeconds(3).withNano(0);
        JsonNode draft = okData(call(HttpMethod.POST, "/api/campaign-drafts", operator,
                Map.of("requestId", newRequestId(), "dsl", dsl("澄露护肤驳回测试", sendAt.toString()))), HttpStatus.OK);
        long campaignId = okData(call(HttpMethod.POST, "/api/campaign-drafts/" + draft.path("draftId").asLong()
                + "/confirm", operator, null), HttpStatus.OK).path("campaignId").asLong();

        String decisionPath = "/api/campaigns/" + campaignId + "/decision";
        var rejection = Map.of("revision", 1, "approve", false, "reason", "人群范围需要重新核对");
        var concurrentReject = CompletableFuture.supplyAsync(
                () -> okData(call(HttpMethod.POST, decisionPath, admin, rejection), HttpStatus.OK));
        JsonNode decision = okData(call(HttpMethod.POST, decisionPath, admin, rejection), HttpStatus.OK);
        assertThat(concurrentReject.get(10, TimeUnit.SECONDS).path("idempotent").asBoolean())
                .isNotEqualTo(decision.path("idempotent").asBoolean());
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id=?", String.class, campaignId))
                .isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("SELECT approval_status FROM campaign WHERE id=?", String.class, campaignId))
                .isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("SELECT approved_version FROM campaign WHERE id=?", Integer.class, campaignId))
                .isNull();

        // Same rejected revision can never be approved afterwards.
        assertThat(call(HttpMethod.POST, "/api/campaigns/" + campaignId + "/decision", admin,
                Map.of("revision", 1, "approve", true, "reason", "改判")).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        while (LocalDateTime.now().isBefore(sendAt.toLocalDateTime().plusSeconds(1))) {
            Thread.sleep(200);
        }
        selection.execute();
        Thread.sleep(1500);
        assertThat(count("SELECT COUNT(*) FROM campaign_execution WHERE campaign_id=?", campaignId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM delivery_task WHERE campaign_id=?", campaignId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM in_app_message WHERE campaign_id=?", campaignId)).isZero();
    }
}
