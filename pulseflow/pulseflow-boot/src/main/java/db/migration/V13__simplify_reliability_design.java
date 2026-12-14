package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Reliability convergence cutover. MySQL DDL is non-transactional, so every destructive
 * step runs after the data it depends on has been resolved.
 *
 * <p>1. Resolve legacy PENDING marketing clicks. A pending click used to wait for a
 * separately visible send receipt; the click fact no longer depends on delivery state.
 * Trusted clicks that still point at a deliverable task are promoted to VALID and their
 * canonical click fact is materialized. Everything else becomes a terminal REJECTED fact.
 *
 * <p>2. Retain and simplify the marketing-decision compensation outbox. EVENT_REPLAY rows
 * keep their status, retry count and backoff; PROCESSING rows are requeued because their
 * previous executor no longer exists; exhausted rows become FAILED. MARKETING_CLICK rows
 * are removed with the click-visibility mechanism. The full payload is dropped because a
 * replay reloads the canonical event from {@code user_event} by eventId.
 *
 * <p>3. Move attribution scheduling from Redis to MySQL: a due-time column, a bounded
 * scan index and a retry budget. PENDING rows keep their existing grace deadline.
 */
public class V13__simplify_reliability_design extends BaseJavaMigration {
    @Override public boolean canExecuteInTransaction() { return false; }
    @Override public Integer getChecksum() { return 13002; }

    @Override public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();

        simplifyCompensation(c);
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
    }

    /**
     * Keep only the marketing-decision replay business. Historical unfinished rows remain
     * the recovery basis after the upgrade; only rows whose mechanism no longer exists are
     * deleted.
     */
    private void simplifyCompensation(Connection c) throws SQLException {
        // The data-normalisation statements reference columns that are dropped below.
        // Skip them on a rerun after a partial DDL failure where those columns are gone.
        if (columnExists(c, "data_compensation_task", "task_type")) {
            execute(c, "DELETE FROM data_compensation_task WHERE task_type = 'MARKETING_CLICK'");

            // Use the historical per-row budget before the column is dropped.
            execute(c, "UPDATE data_compensation_task SET status = 'FAILED', locked_at = NULL, "
                    + "next_retry_at = NULL, last_error = 'RETRY_EXHAUSTED' "
                    + "WHERE task_type = 'EVENT_REPLAY' AND status = 'PROCESSING' "
                    + "AND retry_count >= max_retry");
            execute(c, "UPDATE data_compensation_task SET status = 'PENDING', locked_at = NULL, "
                    + "next_retry_at = NOW() "
                    + "WHERE task_type = 'EVENT_REPLAY' AND status = 'PROCESSING'");
            execute(c, "UPDATE data_compensation_task SET status = 'FAILED', next_retry_at = NULL, "
                    + "last_error = 'RETRY_EXHAUSTED' "
                    + "WHERE task_type = 'EVENT_REPLAY' AND status = 'PENDING' "
                    + "AND retry_count >= max_retry");
            execute(c, "UPDATE data_compensation_task SET next_retry_at = NOW() "
                    + "WHERE task_type = 'EVENT_REPLAY' AND status = 'PENDING' AND next_retry_at IS NULL");
        }

        dropIndex(c, "data_compensation_task", "uk_event_task");
        addUniqueIndex(c, "data_compensation_task", "uk_event", "(event_id)");

        dropColumn(c, "data_compensation_task", "task_type");
        dropColumn(c, "data_compensation_task", "payload");
        dropColumn(c, "data_compensation_task", "max_retry");

        if (!columnExists(c, "data_compensation_task", "created_at")) {
            execute(c, "ALTER TABLE data_compensation_task ADD COLUMN created_at DATETIME NULL");
        }
        execute(c, "UPDATE data_compensation_task SET created_at = updated_at WHERE created_at IS NULL");
        execute(c, "ALTER TABLE data_compensation_task MODIFY COLUMN created_at "
                + "DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP");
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

    private boolean columnExists(Connection c, String table, String name) throws SQLException {
        return scalar(c, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = '" + table + "' AND column_name = '" + name + "'") > 0;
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
        if (!columnExists(c, table, name)) {
            execute(c, "ALTER TABLE " + table + " ADD COLUMN " + name + " " + definition);
        }
    }

    private void dropColumn(Connection c, String table, String name) throws SQLException {
        if (columnExists(c, table, name)) {
            execute(c, "ALTER TABLE " + table + " DROP COLUMN " + name);
        }
    }

    private void addIndex(Connection c, String table, String name, String definition) throws SQLException {
        if (!indexExists(c, table, name)) {
            execute(c, "ALTER TABLE " + table + " ADD INDEX " + name + " " + definition);
        }
    }

    private void addUniqueIndex(Connection c, String table, String name, String definition) throws SQLException {
        if (!indexExists(c, table, name)) {
            execute(c, "ALTER TABLE " + table + " ADD UNIQUE INDEX " + name + " " + definition);
        }
    }

    private boolean indexExists(Connection c, String table, String name) throws SQLException {
        return scalar(c, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() "
                + "AND table_name = '" + table + "' AND index_name = '" + name + "'") > 0;
    }

    private void dropIndex(Connection c, String table, String name) throws SQLException {
        if (indexExists(c, table, name)) {
            execute(c, "ALTER TABLE " + table + " DROP INDEX " + name);
        }
    }
}
