package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Reliability convergence cutover. MySQL DDL is non-transactional, so every destructive
 * step runs after the data it depends on has been resolved and audited.
 *
 * <p>1. Resolve legacy PENDING marketing clicks. A pending click used to wait for a
 * separately visible send receipt; the click fact no longer depends on delivery state.
 * Trusted clicks that still point at a deliverable task are promoted to VALID and their
 * canonical click fact is materialized. Everything else becomes a terminal REJECTED fact.
 *
 * <p>2. Audit unfinished event-replay compensation rows. The Kafka consumer now
 * propagates decision failures, so this table is retired. Unfinished rows cannot be
 * replayed by SQL because the decision needs the application; their eventIds are printed
 * for operational resubmission through {@code POST /api/events} (persistence is idempotent
 * and the canonical event is reloaded from MySQL before the decision runs again).
 *
 * <p>3. Move attribution scheduling from Redis to MySQL: a due-time column, a bounded
 * scan index and a retry budget. PENDING rows keep their existing grace deadline.
 */
public class V13__simplify_reliability_design extends BaseJavaMigration {
    @Override public boolean canExecuteInTransaction() { return false; }
    @Override public Integer getChecksum() { return 13001; }

    @Override public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();

        auditRetiredCompensation(c);
        resolvePendingClicks(c);

        addColumn(c, "attribution_task", "retry_count",
                "INT NOT NULL DEFAULT 0 COMMENT 'Consecutive execution failures'");
        addColumn(c, "attribution_task", "next_retry_at",
                "DATETIME(3) NULL COMMENT 'Earliest execution time (grace or retry backoff)'");
        addColumn(c, "attribution_task", "last_error",
                "VARCHAR(128) NULL COMMENT 'Safe failure code, never a raw payload'");
        execute(c, "ALTER TABLE attribution_task "
                + "MODIFY COLUMN status ENUM('PENDING','MATCHED','EXPIRED','FAILED') NOT NULL DEFAULT 'PENDING'");
        execute(c, "UPDATE attribution_task SET next_retry_at = grace_until "
                + "WHERE next_retry_at IS NULL AND status = 'PENDING'");

        dropIndex(c, "attribution_task", "idx_attribution_status_id");
        addIndex(c, "attribution_task", "idx_attribution_due", "(status, next_retry_at)");
        dropIndex(c, "user_event", "idx_pending_marketing_click");

        execute(c, "ALTER TABLE user_event MODIFY COLUMN marketing_click_status VARCHAR(16) NOT NULL "
                + "DEFAULT 'NONE' COMMENT 'NONE/VALID/REJECTED'");

        execute(c, "DROP TABLE data_compensation_task");
    }

    /** The compensation table is the only evidence of unfinished decisions. Print it before the drop. */
    private void auditRetiredCompensation(Connection c) throws SQLException {
        long replayPending = scalar(c, "SELECT COUNT(*) FROM data_compensation_task "
                + "WHERE task_type = 'EVENT_REPLAY' AND status IN ('PENDING','PROCESSING')");
        long clickPending = scalar(c, "SELECT COUNT(*) FROM data_compensation_task "
                + "WHERE task_type = 'MARKETING_CLICK' AND status IN ('PENDING','PROCESSING')");
        StringBuilder sample = new StringBuilder();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT event_id FROM data_compensation_task "
                     + "WHERE task_type = 'EVENT_REPLAY' AND status IN ('PENDING','PROCESSING') "
                     + "ORDER BY id LIMIT 20")) {
            while (rs.next()) {
                if (!sample.isEmpty()) sample.append(',');
                sample.append(rs.getString(1));
            }
        }
        System.out.printf("V13 compensation cutover: unfinished EVENT_REPLAY=%d (sample eventIds=%s), "
                        + "unfinished MARKETING_CLICK=%d. Resubmit sampled eventIds through POST /api/events "
                        + "if their decision must be rebuilt; persistence is idempotent.%n",
                replayPending, sample, clickPending);
    }

    /**
     * The verification predicate mirrors {@code ClickEventService}: trusted source, integral
     * positive taskId, existing task owned by the same user, and a task that can still deliver.
     */
    private void resolvePendingClicks(Connection c) throws SQLException {
        String trustedPending = "e.event_type = 'CLICK' AND e.marketing_click_status = 'PENDING' "
                + "AND e.marketing_trusted = 1 "
                + "AND JSON_TYPE(JSON_EXTRACT(e.properties, '$.taskId')) IN ('INTEGER','UNSIGNED INTEGER') "
                + "AND JSON_EXTRACT(e.properties, '$.taskId') > 0 "
                + "AND t.status NOT IN ('CANCELLED','FAILED')";
        String taskJoin = "JOIN delivery_task t "
                + "ON t.id = CAST(JSON_UNQUOTE(JSON_EXTRACT(e.properties, '$.taskId')) AS UNSIGNED) "
                + "AND t.user_id = e.user_id ";

        execute(c, "INSERT INTO click_event "
                + "(source_event_id, user_id, task_id, click_time, click_source, properties) "
                + "SELECT e.event_id, e.user_id, t.id, e.effective_event_time, t.channel, e.properties "
                + "FROM user_event e " + taskJoin
                + "WHERE " + trustedPending + " "
                + "ON DUPLICATE KEY UPDATE source_event_id = VALUES(source_event_id)");
        execute(c, "UPDATE user_event e " + taskJoin
                + "SET e.marketing_click_status = 'VALID', e.marketing_click_reason = NULL "
                + "WHERE " + trustedPending);
        execute(c, "UPDATE user_event SET marketing_click_status = 'REJECTED', "
                + "marketing_click_reason = 'LEGACY_PENDING_UNRESOLVED' "
                + "WHERE marketing_click_status = 'PENDING'");
    }

    private long scalar(Connection c, String query) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(query)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** IF guards allow an operator to rerun after a MySQL DDL failure and Flyway repair. */
    private void addColumn(Connection c, String table, String name, String definition) throws SQLException {
        if (scalar(c, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = '" + table + "' AND column_name = '" + name + "'") == 0) {
            execute(c, "ALTER TABLE " + table + " ADD COLUMN " + name + " " + definition);
        }
    }

    private void addIndex(Connection c, String table, String name, String definition) throws SQLException {
        if (scalar(c, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() "
                + "AND table_name = '" + table + "' AND index_name = '" + name + "'") == 0) {
            execute(c, "ALTER TABLE " + table + " ADD INDEX " + name + " " + definition);
        }
    }

    private void dropIndex(Connection c, String table, String name) throws SQLException {
        if (scalar(c, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() "
                + "AND table_name = '" + table + "' AND index_name = '" + name + "'") > 0) {
            execute(c, "ALTER TABLE " + table + " DROP INDEX " + name);
        }
    }
}
