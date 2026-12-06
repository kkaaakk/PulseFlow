package benchmark;

import com.pulseflow.campaign.preview.SqlAudiencePreviewService;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.event.service.EventPersistenceService;
import com.pulseflow.job.handler.CampaignSelectionJob;
import com.pulseflow.profile.service.ProfileService;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.pulseflow.common.util.BehaviorWindow.ACTIVE_DAYS;
import static com.pulseflow.common.util.BehaviorWindow.ORDER_COUNT;

final class CacheChecks {
    private static final long USER = 6_000_001;
    private static final long CAMPAIGN = 61001;
    private final Bench bench;
    private final BufferedReader control = new BufferedReader(new InputStreamReader(System.in));
    private int failures;

    CacheChecks(Bench bench) {
        this.bench = bench;
    }

    void run() {
        scenario(1, "Committed page is readable in Redis and MySQL", this::committedCache);
        scenario(2, "A lost connection at commit leaves the prior MySQL and Redis values", this::commitFailure);
        scenario(4, "Expired keys are queried and refilled as one batch", this::expiry);
        scenario(5, "Racing refill returns a complete snapshot and preserves original staleness limits", this::race);
        scenario(6, "Refill never extends the absolute snapshot freshness deadline", this::maxAge);
        scenario(7, "Nonzero order count becomes an explicit zero in MySQL and Redis", this::resetToZero);
        scenario(8, "Window waits until the daily marker is committed", this::waitForDaily);
        scenario(9, "Natural-day windows roll and late previous-day facts enter after the daily rerun", this::crossDay);
        scenario(10, "Missing and stale snapshots keep one scheduled execution pending until recovery", this::selection);
        scenario(3, "MySQL commits during a real Redis outage and remains readable via fallback", this::outage);
        bench.check(failures == 0, failures + " reliability scenarios failed");
    }

    private void scenario(int id, String expected, Callable<Map<String, Object>> probe) {
        long start = System.nanoTime();
        try {
            reset();
            var result = probe.call();
            bench.emit("reliability", "id", id, "expected", expected, "status", "PASS",
                    "total_ms", Bench.ms(start), "observed", result);
        } catch (Exception failure) {
            failures++;
            bench.emit("reliability", "id", id, "expected", expected, "status", "FAIL",
                    "total_ms", Bench.ms(start), "observed", failure.toString());
            failure.printStackTrace();
        }
    }

    private void reset() {
        var existing = bench.jdbc.queryForList("SELECT user_id FROM user_profile", Long.class);
        bench.check(existing.stream().allMatch(id -> id >= USER && id < USER + 1000), "Unexpected reliability accounts");
        bench.clear(existing);
        bench.jdbc.update("UPDATE campaign SET status='PAUSED' WHERE id=?", CAMPAIGN);
        for (String table : List.of("campaign_rule", "delivery_task", "campaign_execution", "campaign",
                "in_app_message", "attribution_task", "attribution_record", "data_compensation_task",
                "user_behavior_summary", "user_metric_job_day", "user_metric_daily",
                "user_metric_hourly", "user_event", "user_profile")) {
            bench.jdbc.update("DELETE FROM " + table);
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.now().withNano(0);
    }

    private void accounts(int count) {
        var data = Bench.ids(USER, count).stream().map(id -> new Object[]{ id }).toList();
        bench.jdbc.batchUpdate("INSERT INTO user_profile(user_id) VALUES (?)", data);
    }

    private void fact(long user, String suffix, String event, LocalDateTime time, Map<String, Object> properties) {
        var response = bench.ctx.getBean(EventPersistenceService.class).persist(Map.of(
                "eventId", "cache-check-" + user + "-" + suffix, "userId", user,
                "eventType", event, "targetId", 1234L, "eventTime", time.toString(),
                "receivedAt", now().toString(), "effectiveEventTime", time.toString(), "properties", properties));
        bench.check(response.isOk(), "Fixture fact did not commit");
    }

    private void roll(LocalDateTime now) {
        bench.daily.rebuildRecentDays(now.toLocalDate());
        bench.windows.calculate(now);
    }

    private long count(String sql, Object... args) {
        return bench.jdbc.queryForObject(sql, Long.class, args);
    }

    private int stored(long user, String metric) {
        return bench.jdbc.queryForObject("SELECT metric_value FROM user_behavior_summary WHERE user_id=? AND metric_type=?",
                BigDecimal.class, user, metric).intValueExact();
    }

    private int cached(long user, String metric) {
        return new BigDecimal(bench.hash(user).get(metric)).intValueExact();
    }

    private void waitFor(BooleanSupplier ready, Duration limit) throws InterruptedException {
        long start = System.nanoTime();
        while (!ready.getAsBoolean()) {
            bench.check(Bench.ms(start) < limit.toMillis(), "Timed out after " + limit);
            Thread.sleep(25);
        }
    }

    private Map<String, Object> committedCache() {
        accounts(2);
        var time = now();
        fact(USER, "view", "CONTENT_VIEW", time, Map.of());
        bench.daily.rebuildRecentDays(time.toLocalDate());
        long start = System.nanoTime();
        bench.windows.calculate(time);
        double recovery = Bench.ms(start);
        var fields = bench.hash(USER).readAllMap();
        bench.check(stored(USER, ACTIVE_DAYS) == 1 && cached(USER, ACTIVE_DAYS) == 1
                && fields.keySet().equals(Bench.CACHE_FIELDS) && time.toString().equals(fields.get("calculated_at"))
                && cached(USER + 1, ACTIVE_DAYS) == 0, "Committed data differs from cache");
        return Map.of("db_active_days", 1, "cache_fields", fields, "zero_account_cached", true, "recovery_ms", recovery);
    }

    private Map<String, Object> commitFailure() {
        accounts(1);
        var time = now();
        roll(time);
        fact(USER, "view", "CONTENT_VIEW", time, Map.of());
        var connectionKilled = new AtomicInteger();
        var failMySqlCommit = Bench.proxy(bench.summaries, (method, args) -> !"upsertWindows".equals(method) ? null : () -> {
            long id = count("SELECT CONNECTION_ID()");
            try (var other = bench.jdbc.getDataSource().getConnection(); var statement = other.createStatement()) {
                statement.execute("KILL CONNECTION " + id);
                connectionKilled.incrementAndGet();
            } catch (SQLException e) {
                throw new IllegalStateException("Fault injection failed", e);
            }
        });
        RuntimeException detected = null;
        try {
            bench.job(failMySqlCommit, bench.profiles).calculate(time);
        } catch (RuntimeException e) {
            detected = e;
        }
        bench.check(connectionKilled.get() == 1 && detected != null && stored(USER, ACTIVE_DAYS) == 0
                && cached(USER, ACTIVE_DAYS) == 0, "Uncommitted window escaped the transaction or injection did not run");
        long recovery = System.nanoTime();
        bench.windows.calculate(now());
        bench.check(stored(USER, ACTIVE_DAYS) == 1 && cached(USER, ACTIVE_DAYS) == 1, "Retry did not recover window");
        return Map.of("mysql_connections_killed", 1, "error", detected.getClass().getName(),
                "db_and_cache_during_failure", 0, "db_and_cache_after_retry", 1, "recovery_ms", Bench.ms(recovery));
    }

    private Map<String, Object> expiry() throws Exception {
        accounts(2);
        var time = now();
        fact(USER, "view", "CONTENT_VIEW", time, Map.of());
        roll(time);
        List<Long> users = Bench.ids(USER, 2);
        for (long id : users) bench.hash(id).expire(Duration.ofMillis(120));
        long start = System.nanoTime();
        waitFor(() -> users.stream().noneMatch(id -> bench.hash(id).isExists()), Duration.ofSeconds(4));
        var queries = new AtomicInteger();
        var mapper = Bench.proxy(bench.summaries, (method, args) -> {
            if (method.equals("selectFreshWindows") && users.equals(args[0])) queries.incrementAndGet();
            return null;
        });
        var profiles = new ProfileService(bench.redis, mapper, bench.tags, 600, 900);
        long refillStarted = System.nanoTime();
        var result = profiles.requireWindowMetrics(users, now());
        double refill = Bench.ms(refillStarted);
        bench.check(queries.get() == 1 && result.size() == 2 && cached(USER, ACTIVE_DAYS) == 1
                && cached(USER + 1, ACTIVE_DAYS) == 0, "Expired keys failed to refill as one batch");
        return Map.of("expired_users", 2, "mysql_batch_queries", queries.get(), "refill_ms", refill,
                "recovery_ms", Bench.ms(start));
    }

    private Map<String, Object> race() throws Exception {
        accounts(1);
        var time = now();
        var old = time.minusSeconds(20);
        roll(old);
        bench.clear(List.of(USER));
        var dbRead = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var paused = Bench.proxy(bench.summaries, (method, args) ->
                method.equals("selectFreshWindows") ? () -> {
                    dbRead.countDown();
                    try {
                        bench.check(resume.await(10, TimeUnit.SECONDS), "Timed out releasing old DB read");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                } : null);
        var reader = new ProfileService(bench.redis, paused, bench.tags, 600, 900);
        var read = CompletableFuture.supplyAsync(() -> reader.requireWindowMetrics(List.of(USER), time));
        long refresh = System.nanoTime();
        try {
            bench.check(dbRead.await(10, TimeUnit.SECONDS), "Refill did not read the old DB snapshot");
            fact(USER, "view", "CONTENT_VIEW", time, Map.of());
            bench.windows.calculate(time);
            bench.check(stored(USER, ACTIVE_DAYS) == 1 && cached(USER, ACTIVE_DAYS) == 1,
                    "Refresh did not replace the initial value");
        } finally {
            resume.countDown();
        }
        bench.check(read.get(10, TimeUnit.SECONDS).get(USER).get(ACTIVE_DAYS).intValueExact() == 0,
                "Overlapping read did not use the snapshot it read");
        var fields = bench.hash(USER).readAllMap();
        long deadline = old.plusSeconds(900).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        bench.check(fields.keySet().equals(Bench.CACHE_FIELDS) && bench.hash(USER).getExpireTime() <= deadline,
                "Concurrent refill left an incomplete or over-age hash");
        boolean overwritten = fields.get("calculated_at").equals(old.toString());
        int cacheAfterRace = new BigDecimal(fields.get(ACTIVE_DAYS)).intValueExact();
        long start = System.nanoTime();
        bench.windows.calculate(now());
        bench.check(cached(USER, ACTIVE_DAYS) == 1, "Scheduled refresh did not restore the current cache");
        return Map.of("old_refill_overwrote_new_cache", overwritten, "mysql_after_race", 1,
                "redis_after_race", cacheAfterRace, "redis_after_retry", 1,
                "overlap_and_first_refresh_ms", Bench.ms(refresh), "recovery_ms", Bench.ms(start));
    }

    private Map<String, Object> maxAge() throws Exception {
        accounts(1);
        var old = now().minusSeconds(895);
        roll(old);
        bench.clear(List.of(USER));
        long deadline = old.plusSeconds(900).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long start = System.nanoTime();
        bench.profiles.requireWindowMetrics(List.of(USER), now());
        long expireAt = bench.hash(USER).getExpireTime();
        bench.clear(List.of(USER));
        bench.profiles.requireWindowMetrics(List.of(USER), now());
        long expireRefill = bench.hash(USER).getExpireTime();
        bench.check(expireAt == deadline && expireRefill == deadline, "Read refill extended the absolute TTL");
        waitFor(() -> !bench.hash(USER).isExists(), Duration.ofSeconds(7));
        bench.check(bench.profiles.readCurrentWindowMetrics(List.of(USER), LocalDateTime.now().plusSeconds(1)).isEmpty(),
                "Age-expired snapshot was admitted");
        double rejectedAt = Bench.ms(start);
        long recovery = System.nanoTime();
        bench.windows.calculate(now());
        bench.check(bench.profiles.requireWindowMetrics(List.of(USER), now()).containsKey(USER),
                "A current snapshot did not restore the read");
        return Map.of("first_expire_epoch_ms", expireAt, "second_expire_epoch_ms", expireRefill,
                "expected_expire_epoch_ms", deadline, "expired_and_rejected_ms", rejectedAt,
                "recovery_ms", Bench.ms(recovery));
    }

    private Map<String, Object> resetToZero() {
        accounts(1);
        var time = now();
        var window = new BehaviorWindow(time.toLocalDate());
        fact(USER, "new-pay", "ORDER_PAID", time, Map.of("orderId", "same", "price", 0));
        roll(time);
        bench.check(stored(USER, ORDER_COUNT) == 1 && cached(USER, ORDER_COUNT) == 1, "Positive fixture missing");
        fact(USER, "earlier-pay", "ORDER_PAID", window.purchaseStart().minusSeconds(1),
                Map.of("orderId", "same", "price", 0));
        long start = System.nanoTime();
        bench.windows.calculate(now());
        bench.check(stored(USER, ORDER_COUNT) == 0 && cached(USER, ORDER_COUNT) == 0, "Old positive window survived");
        return Map.of("before", 1, "mysql_after", 0, "redis_after", 0, "recovery_ms", Bench.ms(start));
    }

    private Map<String, Object> waitForDaily() {
        accounts(1);
        var time = now();
        fact(USER, "yesterday", "CONTENT_VIEW", time.minusDays(1), Map.of());
        bench.windows.calculate(time);
        bench.check(count("SELECT COUNT(*) FROM user_behavior_summary") == 0
                && count("SELECT COUNT(*) FROM user_metric_job_day") == 0 && !bench.hash(USER).isExists(),
                "Window ran before daily readiness");
        long start = System.nanoTime();
        roll(time);
        bench.check(stored(USER, ACTIVE_DAYS) == 1 && cached(USER, ACTIVE_DAYS) == 1, "Window remained unavailable");
        return Map.of("early_summary_rows", 0, "ready_summary_rows", 3, "recovery_ms", Bench.ms(start));
    }

    private Map<String, Object> crossDay() {
        accounts(1);
        var time = now();
        var previous = time.toLocalDate().minusDays(1).atTime(23, 59);
        var previousWindow = new BehaviorWindow(previous.toLocalDate());
        fact(USER, "rolling-out", "CONTENT_VIEW", previousWindow.activityStart(), Map.of());
        roll(previous);
        bench.check(stored(USER, ACTIVE_DAYS) == 1, "Previous natural-day window missing boundary fact");
        roll(time);
        bench.check(stored(USER, ACTIVE_DAYS) == 0 && cached(USER, ACTIVE_DAYS) == 0, "Boundary did not roll");
        fact(USER, "late", "CONTENT_VIEW", previous.minusHours(8), Map.of());
        bench.windows.calculate(now());
        bench.check(stored(USER, ACTIVE_DAYS) == 0, "Unrolled late past-day event unexpectedly visible");
        long start = System.nanoTime();
        roll(now());
        bench.check(stored(USER, ACTIVE_DAYS) == 1 && cached(USER, ACTIVE_DAYS) == 1, "Late event not rolled into window");
        return Map.of("previous_day_active", 1, "after_date_roll", 0, "before_late_rollup", 0,
                "after_late_rollup", 1, "recovery_ms", Bench.ms(start));
    }

    private void retime(long user, LocalDateTime calculatedAt) {
        var window = new BehaviorWindow(calculatedAt.toLocalDate());
        bench.jdbc.update("""
                UPDATE user_behavior_summary SET calculated_at=?, window_end=?,
                    window_start=IF(metric_type='active_days_7d',?,?) WHERE user_id=?
                """, calculatedAt, window.endExclusive(), window.activityStart(), window.purchaseStart(), user);
    }

    private void assertPending() {
        bench.check(count("SELECT COUNT(*) FROM campaign_execution WHERE campaign_id=? AND status='PENDING' "
                + "AND retry_count=0", CAMPAIGN) == 1, "Selection did not pause");
        var users = bench.jdbc.queryForList("SELECT user_id FROM delivery_task WHERE campaign_id=?", Long.class, CAMPAIGN);
        bench.check(users.isEmpty() || users.equals(List.of(USER)), "Earlier page produced incorrect or duplicate tasks");
    }

    private Map<String, Object> selection() throws Exception {
        accounts(501);
        var time = now();
        long buyer = USER + 1;
        long incomplete = USER + 2;
        long lastPage = USER + 500;
        for (long id : List.of(USER, buyer)) {
            fact(id, "today", "CONTENT_VIEW", time, Map.of());
            fact(id, "yesterday", "ADD_CART", time.minusDays(1), Map.of("cartItemId", "user-only"));
        }
        roll(time);
        var pending = bench.ctx.getBean(CampaignSelectionJob.class);
        var preview = bench.ctx.getBean(SqlAudiencePreviewService.class);
        bench.jdbc.update("""
                INSERT INTO campaign(id,name,trigger_type,channel,message_template,status,next_trigger_at)
                VALUES (?,'PF_TEST_VALIDATION','SCHEDULED','IN_APP','PF isolated recall','ACTIVE',?)
                """, CAMPAIGN, time.minusSeconds(5));
        bench.jdbc.update("DELETE FROM user_behavior_summary WHERE user_id=? AND metric_type='spend_30d'", incomplete);
        bench.clear(List.of(incomplete));
        bench.check(preview.preview(Bench.audienceDsl()).getEstimatedCount() == null, "Incomplete preview produced a count");
        pending.execute();
        bench.check(count("SELECT COUNT(*) FROM campaign_execution WHERE campaign_id=?", CAMPAIGN) == 0
                && count("SELECT COUNT(*) FROM delivery_task WHERE campaign_id=?", CAMPAIGN) == 0
                && time.minusSeconds(5).equals(bench.jdbc.queryForObject(
                        "SELECT next_trigger_at FROM campaign WHERE id=?", LocalDateTime.class, CAMPAIGN)),
                "Missing first-page snapshot did not hold the due slot");
        bench.windows.calculate(now());
        retime(lastPage, now().minusMinutes(16));
        bench.clear(List.of(lastPage));
        fact(buyer, "new-payment", "ORDER_PAID", now(), Map.of("orderId", "new", "price", 25));
        bench.check(cached(buyer, ORDER_COUNT) == 0, "Buyer cache was already refreshed");
        pending.execute();
        assertPending();
        long execution = count("SELECT id FROM campaign_execution WHERE campaign_id=?", CAMPAIGN);
        long start = System.nanoTime();
        retime(lastPage, now());
        bench.check(preview.previewUserIds(Bench.audienceDsl(), 501).equals(List.of(USER)),
                "Latest settled payment did not veto stale buyer cache in preview");
        pending.execute();
        waitFor(() -> count("SELECT COUNT(*) FROM delivery_task WHERE campaign_id=? AND status='SENT'", CAMPAIGN) == 1,
                Duration.ofSeconds(20));
        double recovered = Bench.ms(start);
        pending.execute();
        var sent = bench.jdbc.queryForList("SELECT user_id FROM delivery_task WHERE campaign_id=?", Long.class, CAMPAIGN);
        bench.check(count("SELECT COUNT(*) FROM campaign_execution WHERE id=? AND status='DONE'", execution) == 1
                && sent.equals(List.of(USER)) && count("SELECT COUNT(*) FROM in_app_message WHERE user_id=?", USER) == 1,
                "Recovered selection queued duplicate or incorrect in-app messages");
        return Map.of("paused_with_missing", true, "paused_with_stale", true, "execution_reused", true,
                "buyer_with_stale_cache_excluded", true, "matched_and_sent", sent.size(), "recovery_ms", recovered);
    }

    private void redisControl(String operation) throws Exception {
        bench.emit("redis_control", "action", operation);
        bench.check("ok".equals(control.readLine()), "Compose did not confirm Redis " + operation);
    }

    private Map<String, Object> outage() throws Exception {
        accounts(1000);
        var time = now();
        roll(time);
        fact(USER, "view", "CONTENT_VIEW", time, Map.of());
        boolean committed = false;
        double windowDuringOutage = 0;
        redisControl("stop");
        try {
            long start = System.nanoTime();
            bench.windows.calculate(now());
            windowDuringOutage = Bench.ms(start);
            committed = stored(USER, ACTIVE_DAYS) == 1;
            bench.check(committed, "Window MySQL commit did not survive Redis outage");
            for (int size : List.of(100, 500, 1000)) {
                bench.queryDuringOutage(Bench.ids(USER, size), now());
            }
        } finally {
            redisControl("start");
        }
        long recovery = System.nanoTime();
        waitFor(() -> bench.redis.getNodesGroup().pingAll(), Duration.ofSeconds(20));
        long restored = System.nanoTime();
        var cacheBefore = bench.hash(USER).get(ACTIVE_DAYS);
        bench.windows.calculate(now());
        bench.check(cached(USER, ACTIVE_DAYS) == 1, "A later active refresh did not repair Redis");
        return Map.of("mysql_committed_while_redis_down", committed, "window_job_during_outage_ms", windowDuringOutage,
                "cache_after_restart_before_refresh", String.valueOf(cacheBefore), "cache_after_refresh", 1,
                "recovery_ms", Bench.ms(recovery), "refresh_after_restart_ms", Bench.ms(restored));
    }
}
