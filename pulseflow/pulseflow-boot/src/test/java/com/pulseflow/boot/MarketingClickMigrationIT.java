package com.pulseflow.boot;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.*;

/** Upgrade a populated V7 database; legacy facts/attribution IDs must survive. */
@EnabledIfEnvironmentVariable(named="PULSEFLOW_TEST_DOCKER",matches="true")
@Testcontainers
class MarketingClickMigrationIT {
    @Container static final MySQLContainer<?> MYSQL=new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("pulseflow_click_upgrade").withUsername("test").withPassword("test");

    /**
     * Stepwise upgrade helper. Flyway 9 does not treat later, unapplied versions as a
     * validation error, so each stage validates only what has been applied.
     */
    Flyway flyway(String target) {
        var config = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword())
                .locations("classpath:db/migration");
        if (target != null) config.target(target);
        return config.load();
    }

    @Test void upgradePreservesLegacyIdsFailsClosedAndEnforcesSourceUniqueness() {
        flyway("7").migrate();
        JdbcTemplate jdbc=new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()));
        jdbc.execute("INSERT INTO user_event (event_id,user_id,event_type,event_time,received_at,effective_event_time,properties) "
                + "VALUES ('legacy-click',10,'CLICK',NOW(),NOW(),NOW(),'{\"taskId\":5}')");
        jdbc.execute("INSERT INTO click_event (id,user_id,task_id,click_time) VALUES (41,10,5,NOW()),(42,10,5,NOW())");
        jdbc.execute("INSERT INTO attribution_record (id,click_event_id,target_event_id,user_id,task_id,credited_at) "
                + "VALUES (51,41,'legacy-order',10,5,NOW())");
        assertThat(flyway("8").migrate().migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM click_event WHERE id IN (41,42) AND source_event_id IS NULL",Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT click_event_id FROM attribution_record WHERE id=51",Long.class)).isEqualTo(41);
        assertThat(jdbc.queryForObject("SELECT marketing_trusted FROM user_event WHERE event_id='legacy-click'",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT marketing_click_status FROM user_event WHERE event_id='legacy-click'",String.class)).isEqualTo("NONE");
        jdbc.execute("INSERT INTO click_event (source_event_id,user_id,task_id,click_time) VALUES ('new-source',10,5,NOW())");
        assertThatThrownBy(()->jdbc.execute("INSERT INTO click_event (source_event_id,user_id,task_id,click_time) VALUES ('new-source',10,5,NOW())"))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(flyway("8").migrate().migrationsExecuted).isZero();
        flyway("8").validate();
    }

    /**
     * V13 resolves legacy PENDING clicks deterministically, keeps every unfinished
     * marketing-decision replay and removes only the retired click-compensation rows.
     */
    @Test void v13ResolvesPendingClicksAndSimplifiesCompensation() {
        flyway("12").migrate();
        JdbcTemplate jdbc=new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()));

        jdbc.execute("INSERT INTO delivery_task(id,campaign_id,user_id,dedup_key,channel,status) "
                + "VALUES (5,9,10,'v13-task','IN_APP','PROCESSING')");
        jdbc.execute("INSERT INTO user_event(event_id,user_id,event_type,event_time,received_at,effective_event_time,"
                + "properties,marketing_trusted,marketing_click_status) VALUES "
                + "('pending-ok',10,'CLICK','2026-10-01 10:00:00','2026-10-01 10:00:00','2026-10-01 10:00:00','{\"taskId\":5}',1,'PENDING'),"
                + "('pending-missing',10,'CLICK','2026-10-01 10:00:00','2026-10-01 10:00:00','2026-10-01 10:00:00','{\"taskId\":77}',1,'PENDING'),"
                + "('pending-untrusted',10,'CLICK','2026-10-01 10:00:00','2026-10-01 10:00:00','2026-10-01 10:00:00','{\"taskId\":5}',0,'PENDING')");
        jdbc.execute("INSERT INTO attribution_task(target_event_id,user_id,target_event_type,target_event_time,grace_until,status) "
                + "VALUES ('v13-order',10,'ORDER_PAID','2026-10-01 10:00:00','2026-10-01 10:05:00','PENDING')");

        // More than the 20 eventIds the retired audit printed: every unfinished replay
        // must survive the upgrade so the simplified job can still process it.
        java.util.List<Object[]> replays = new java.util.ArrayList<>();
        for (int i = 0; i < 25; i++) {
            replays.add(new Object[]{"replay-" + i, "EVENT_REPLAY", "{}", "PENDING", 0, 5});
        }
        replays.add(new Object[]{"replay-processing", "EVENT_REPLAY", "{}", "PROCESSING", 2, 5});
        replays.add(new Object[]{"replay-exhausted", "EVENT_REPLAY", "{}", "PENDING", 5, 5});
        replays.add(new Object[]{"replay-done", "EVENT_REPLAY", "{}", "DONE", 0, 5});
        replays.add(new Object[]{"replay-failed", "EVENT_REPLAY", "{}", "FAILED", 5, 5});
        replays.add(new Object[]{"pending-ok", "MARKETING_CLICK", "{}", "PENDING", 0, 5});
        replays.add(new Object[]{"pending-missing", "MARKETING_CLICK", "{}", "PENDING", 0, 5});
        jdbc.batchUpdate("INSERT INTO data_compensation_task"
                + "(event_id,task_type,payload,status,retry_count,max_retry,next_retry_at) "
                + "VALUES (?,?,?,?,?,?,NOW())", replays);

        assertThat(flyway("13").migrate().migrationsExecuted).isEqualTo(1);

        assertThat(jdbc.queryForObject("SELECT marketing_click_status FROM user_event WHERE event_id='pending-ok'",String.class))
                .isEqualTo("VALID");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM click_event WHERE source_event_id='pending-ok' AND task_id=5",Long.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT marketing_click_status FROM user_event WHERE event_id='pending-missing'",String.class))
                .isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("SELECT marketing_click_reason FROM user_event WHERE event_id='pending-missing'",String.class))
                .isEqualTo("LEGACY_PENDING_UNRESOLVED");
        assertThat(jdbc.queryForObject("SELECT marketing_click_status FROM user_event WHERE event_id='pending-untrusted'",String.class))
                .isEqualTo("REJECTED");

        // Unfinished replays keep their identity, retry count and are all claimable.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM data_compensation_task",Long.class)).isEqualTo(29);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM data_compensation_task WHERE status='PENDING'",Long.class))
                .isEqualTo(26);
        assertThat(jdbc.queryForObject("SELECT retry_count FROM data_compensation_task WHERE event_id='replay-processing'",Integer.class))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM data_compensation_task WHERE event_id='replay-processing'",String.class))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT locked_at FROM data_compensation_task WHERE event_id='replay-processing'",LocalDateTime.class))
                .isNull();
        assertThat(jdbc.queryForObject("SELECT next_retry_at FROM data_compensation_task WHERE event_id='replay-processing'",LocalDateTime.class))
                .isNotNull();
        assertThat(jdbc.queryForObject("SELECT status FROM data_compensation_task WHERE event_id='replay-exhausted'",String.class))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT status FROM data_compensation_task WHERE event_id='replay-done'",String.class))
                .isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT status FROM data_compensation_task WHERE event_id='replay-failed'",String.class))
                .isEqualTo("FAILED");
        // MARKETING_CLICK rows had no remaining business mechanism.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM data_compensation_task WHERE event_id IN "
                + "('pending-ok','pending-missing')",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                + "AND table_name='data_compensation_task' AND column_name IN ('task_type','payload','max_retry')",Long.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                + "AND table_name='data_compensation_task' AND index_name='uk_event'",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                + "AND table_name='data_compensation_task' AND index_name='uk_event_task'",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM data_compensation_task WHERE created_at IS NULL",Long.class))
                .isZero();

        assertThat(jdbc.queryForObject("SELECT next_retry_at FROM attribution_task WHERE target_event_id='v13-order'",LocalDateTime.class))
                .isEqualTo(LocalDateTime.of(2026,10,1,10,5));
        assertThat(jdbc.queryForObject("SELECT retry_count FROM attribution_task WHERE target_event_id='v13-order'",Integer.class))
                .isZero();
        jdbc.execute("UPDATE attribution_task SET status='FAILED' WHERE target_event_id='v13-order'");
        assertThat(jdbc.queryForObject("SELECT status FROM attribution_task WHERE target_event_id='v13-order'",String.class))
                .isEqualTo("FAILED");

        assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name='attribution_task' "
                + "AND index_name='idx_attribution_due'",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                + "AND table_name='user_event' AND index_name='idx_pending_marketing_click'",Long.class)).isZero();
        assertThat(flyway("13").migrate().migrationsExecuted).isZero();
        flyway("13").validate();
    }
}
