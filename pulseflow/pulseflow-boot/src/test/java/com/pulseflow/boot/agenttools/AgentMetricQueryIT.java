package com.pulseflow.boot.agenttools;

import com.pulseflow.boot.agenttools.AgentToolDtos.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs against the actual Flyway schema in CI; local Docker tests are opt-in. */
@EnabledIfEnvironmentVariable(named = "PULSEFLOW_TEST_DOCKER", matches = "true")
@Testcontainers
class AgentMetricQueryIT {
    @Container
    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
            .withDatabaseName("pulseflow_agent_tool_test")
            .withUsername("test")
            .withPassword("test");

    static AgentMetricService service;
    static JdbcTemplate jdbc;

    /**
     * 为真实数据库指标集成测试装配固定触达、点击与归因事实。
     */
    @BeforeAll
    static void prepare() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").load().migrate();
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        com.pulseflow.boot.web.CampaignAccess access = org.mockito.Mockito.mock(com.pulseflow.boot.web.CampaignAccess.class);
        // Unrestricted supervisor read; a plain mock would otherwise default to a numeric owner filter.
        org.mockito.Mockito.when(access.ownerFilter()).thenReturn(null);
        service = new AgentMetricService(new NamedParameterJdbcTemplate(dataSource), access);
        jdbc.execute("INSERT INTO delivery_task (id,campaign_id,user_id,dedup_key,channel) VALUES "
                + "(101,9,1001,'agent-test-101','PUSH'),"
                + "(102,9,1002,'agent-test-102','PUSH'),"
                + "(103,9,1003,'agent-test-103','PUSH'),"
                + "(104,9,1004,'agent-test-104','PUSH')");
        jdbc.execute("UPDATE delivery_task SET first_send_attempt_at='2026-09-02 10:00:00',status='FAILED' WHERE id=104");
        jdbc.execute("UPDATE delivery_task SET status='SENT',sent_at='2026-09-02 10:00:00',"
                + "first_send_attempt_at='2026-09-02 10:00:00' WHERE id IN (101,102,103)");
        // This is a fixed aggregate-SQL contract fixture, not pipeline acceptance.
        // MarketingClickPipelineIT exercises ingestion without inserting click facts.
        for (int i=201;i<=203;i++) {
            long user=i==203?1002:1001;
            String time="2026-09-02 11:0"+(i-201)+":00";
            jdbc.update("INSERT INTO user_event (event_id,user_id,event_type,event_time,received_at,effective_event_time,"
                    + "marketing_trusted,marketing_click_status) VALUES (?,?,'CLICK',?,?,?,1,'VALID')",
                    "metric-source-"+i,user,time,time,time);
            jdbc.update("INSERT INTO click_event (id,user_id,task_id,click_time,source_event_id) VALUES (?,?,?,?,?)",
                    i,user,i==203?102:101,time,"metric-source-"+i);
        }
        jdbc.execute("INSERT INTO attribution_record "
                + "(click_event_id,target_event_id,user_id,campaign_id,task_id,credited_at) VALUES "
                + "(201,'agent-conversion-1',1001,9,101,'2026-09-02 12:00:00'),"
                + "(203,'agent-conversion-2',1002,9,102,'2026-09-02 12:05:00')");
    }

    /**
     * 验证时间段比率与权威计算器口径一致，归因接口仅输出聚合值。
     */
    @Test
    void periodRatesMatchCalculatorSemanticsAndAttributionIsAggregateOnly() {
        TimeRange range = new TimeRange(OffsetDateTime.parse("2026-09-01T00:00:00+08:00"),
                OffsetDateTime.parse("2026-09-08T00:00:00+08:00"));
        Filter campaign = new Filter(FilterField.CAMPAIGN_ID, Operator.EQ, List.of("9"));
        QueryResponse ctr = service.query(new QueryRequest(Metric.CTR, range,
                List.of(campaign), List.of(Dimension.CHANNEL), 10));
        assertThat(ctr.rows()).hasSize(1);
        assertThat(ctr.rows().get(0).value()).isEqualByComparingTo("0.6667");
        assertThat(ctr.sampleSize()).isEqualTo(3);
        QueryResponse conversion = service.query(new QueryRequest(Metric.CONVERSION_RATE, range,
                List.of(campaign), List.of(Dimension.CHANNEL), 10));
        assertThat(conversion.rows().get(0).value()).isEqualByComparingTo("1.0000");
        AttributionResponse attribution = service.attribution(new AttributionRequest(range,
                List.of(campaign), AttributionDimension.MODEL, 10));
        assertThat(attribution.rows().get(0).attributionCount()).isEqualTo(2);
        assertThat(attribution.rows().get(0).uniqueConverters()).isEqualTo(2);
        assertThat(attribution.toString()).doesNotContain("1001", "1002", "target_event_id");
    }
    @Test void attemptCohortExcludesUnsentTasksAndRetainsFailureAndCrossDayRecovery() {
        jdbc.execute("INSERT INTO delivery_task(id,campaign_id,user_id,dedup_key,channel,status,first_send_attempt_at,sent_at) VALUES "
                +"(301,10,1101,'cohort-301','IN_APP','SENT','2026-09-02 23:59:00','2026-09-03 00:01:00'),"
                +"(302,10,1102,'cohort-302','IN_APP','FAILED','2026-09-02 23:59:00',NULL),"
                +"(303,10,1103,'cohort-303','IN_APP','PENDING',NULL,NULL),"
                +"(304,10,1104,'cohort-304','IN_APP','CANCELLED',NULL,NULL)");
        Filter campaign=new Filter(FilterField.CAMPAIGN_ID,Operator.EQ,List.of("10"));
        TimeRange day=new TimeRange(OffsetDateTime.parse("2026-09-02T00:00:00+08:00"),OffsetDateTime.parse("2026-09-03T00:00:00+08:00"));
        assertThat(service.query(new QueryRequest(Metric.SENT,day,List.of(campaign),List.of(),10)).rows().get(0).value()).isEqualByComparingTo("2");
        assertThat(service.query(new QueryRequest(Metric.DELIVERED,day,List.of(campaign),List.of(),10)).rows().get(0).value()).isEqualByComparingTo("1");
        TimeRange next=new TimeRange(day.toExclusive(),OffsetDateTime.parse("2026-09-04T00:00:00+08:00"));
        assertThat(service.query(new QueryRequest(Metric.SENT,next,List.of(campaign),List.of(),10)).rows().get(0).value()).isEqualByComparingTo("0");
    }

}
