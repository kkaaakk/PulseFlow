package com.pulseflow.boot;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V14 migration: fresh install, V13 upgrade, uniqueness and conservative heritage handling. */
@EnabledIfEnvironmentVariable(named = "PULSEFLOW_TEST_DOCKER", matches = "true")
@Testcontainers
class CampaignApprovalMigrationIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("pulseflow_approval_upgrade").withUsername("test").withPassword("test")
            .withCommand("--log-bin-trust-function-creators=1");

    JdbcTemplate jdbc;

    Flyway flyway(String target) {
        var config = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").cleanDisabled(false);
        if (target != null) config.target(target);
        return config.load();
    }

    @BeforeEach
    void prepare() {
        flyway("13").clean();
        flyway("13").migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
    }

    long count(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }

    @Test
    void freshDatabaseMigratesFromV1ToLatest() {
        flyway(null).clean();
        int executed = flyway(null).migrate().migrationsExecuted;
        assertThat(executed).isGreaterThanOrEqualTo(15);
        assertThat(count("SELECT COUNT(*) FROM mcp_client")).isZero();
        flyway(null).validate();
        assertThat(count("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                + "AND table_name='campaign' AND column_name IN ('source_draft_id','business_version',"
                + "'approval_status','approved_version','reviewed_by','reviewed_at','review_reason')")).isEqualTo(7);
        assertThat(count("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                + "AND table_name='campaign_ai_draft' AND column_name IN ('root_id','revision','preview_at')")).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                + "AND table_name='campaign_ai_draft' AND index_name='uk_draft_revision' AND non_unique=0")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                + "AND table_name='campaign' AND index_name='uk_campaign_source_draft' AND non_unique=0")).isEqualTo(1);
    }

    @Test
    void upgradeBackfillsDraftRootsPreservesHistoryAndNeverImplicitlyApproves() {
        jdbc.update("INSERT INTO campaign_ai_draft (request_id,operator_id,source_text,schema_version,dsl_json,"
                + "validation_status,estimated_audience_count,profile_data_version,confirmed_campaign_id) "
                + "VALUES ('legacy-req-1',1024,'legacy text',1,'{}','CONFIRMED',50,'profile-v1',9001),"
                + "('legacy-req-2',1024,'draft only',1,'{}','VALIDATED',10,'profile-v1',NULL)");
        jdbc.update("INSERT INTO campaign (id,name,trigger_type,channel,status,created_by) "
                + "VALUES (9001,'legacy scheduled','SCHEDULED','IN_APP','ACTIVE',1024),"
                + "(9002,'legacy event','EVENT','IN_APP','ACTIVE',1024)");

        assertThat(flyway("14").migrate().migrationsExecuted).isEqualTo(1);

        List<Map<String, Object>> drafts = jdbc.queryForList(
                "SELECT id, root_id, revision, preview_at FROM campaign_ai_draft ORDER BY id");
        for (Map<String, Object> draft : drafts) {
            assertThat(((Number) draft.get("root_id")).longValue())
                    .isEqualTo(((Number) draft.get("id")).longValue());
            assertThat(((Number) draft.get("revision")).intValue()).isEqualTo(1);
            assertThat(draft.get("preview_at")).isNull();
        }
        assertThat(count("SELECT COUNT(*) FROM campaign WHERE id IN (9001,9002) AND source_draft_id IS NULL "
                + "AND approval_status IS NULL AND approved_version IS NULL AND business_version IS NULL")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id=9001", String.class)).isEqualTo("ACTIVE");

        // New CANCELLED state is accepted and historic rows are not rewritten.
        jdbc.update("UPDATE campaign SET status='CANCELLED' WHERE id=9002");
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id=9002", String.class))
                .isEqualTo("CANCELLED");
    }

    @Test
    void v15CreatesNoImplicitClientAndPreservesLegacyRequestIds() {
        flyway("14").migrate();
        var legacy = "mcp:" + java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO campaign_ai_draft (id,root_id,revision,request_id,source_text,schema_version,"
                + "dsl_json,validation_status) VALUES (10,10,1,?,'',1,'{}','VALIDATED')", legacy);
        assertThat(flyway("15").migrate().migrationsExecuted).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM mcp_client")).isZero();
        assertThat(jdbc.queryForObject("SELECT request_id FROM campaign_ai_draft WHERE id=10", String.class))
                .isEqualTo(legacy);
        String insert = "INSERT INTO mcp_client(client_name,operator_id,token_hash,created_by,updated_by) "
                + "VALUES (?,1024,?,1,1)";
        jdbc.update(insert, "test", "0".repeat(64));
        assertThat(count("SELECT COUNT(*) FROM mcp_client WHERE enabled=0 AND scopes=''")).isOne();
        assertThatThrownBy(() -> jdbc.update(insert, "test2", "0".repeat(64)))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void uniqueKeysRejectDuplicateRevisionsAndDuplicateSourceDrafts() {
        flyway("14").migrate();
        jdbc.update("INSERT INTO campaign_ai_draft (id,root_id,revision,request_id,source_text,schema_version,"
                + "dsl_json,validation_status) VALUES (10,10,1,'r1','',1,'{}','VALIDATED')");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO campaign_ai_draft (root_id,revision,request_id,"
                + "source_text,schema_version,dsl_json,validation_status) "
                + "VALUES (10,1,'r2','',1,'{}','VALIDATED')"))
                .isInstanceOf(DuplicateKeyException.class);
        jdbc.update("INSERT INTO campaign_ai_draft (id,root_id,revision,request_id,source_text,schema_version,"
                + "dsl_json,validation_status) VALUES (11,10,2,'r3','',1,'{}','VALIDATED')");

        jdbc.update("INSERT INTO campaign (id,name,trigger_type,channel,status,source_draft_id,business_version) "
                + "VALUES (501,'v1','SCHEDULED','IN_APP','DRAFT',10,1)");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO campaign (id,name,trigger_type,channel,status,"
                + "source_draft_id,business_version) VALUES (502,'v1 copy','SCHEDULED','IN_APP','DRAFT',10,1)"))
                .isInstanceOf(DuplicateKeyException.class);
        // Historic campaigns without a source draft may coexist; unique index ignores NULL.
        jdbc.update("INSERT INTO campaign (id,name,trigger_type,channel,status) VALUES "
                + "(503,'legacy a','EVENT','IN_APP','ACTIVE'),(504,'legacy b','EVENT','IN_APP','ACTIVE')");
        assertThat(count("SELECT COUNT(*) FROM campaign WHERE source_draft_id IS NULL")).isEqualTo(2);
    }
}
