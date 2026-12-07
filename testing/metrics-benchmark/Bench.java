package benchmark;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulseflow.boot.PulseFlowApplication;
import com.pulseflow.campaign.decision.DecisionEngine;
import com.pulseflow.campaign.delay.DelayedTaskManager;
import com.pulseflow.campaign.delivery.DeliveryService;
import com.pulseflow.campaign.dsl.AudienceCondition;
import com.pulseflow.campaign.dsl.AudienceGroup;
import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.preview.SqlAudiencePreviewService;
import com.pulseflow.campaign.validation.CampaignFieldRegistry;
import com.pulseflow.campaign.validation.DslToRuleConverter;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.entity.UserBehaviorSummary;
import com.pulseflow.job.handler.DailyMetricJob;
import com.pulseflow.job.handler.WindowMetricJob;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.CampaignRuleMapper;
import com.pulseflow.mapper.UserBehaviorSummaryMapper;
import com.pulseflow.mapper.UserEventMapper;
import com.pulseflow.mapper.UserMetricDailyMapper;
import com.pulseflow.mapper.UserProfileMapper;
import com.pulseflow.mapper.UserTagMapper;
import com.pulseflow.profile.service.ProfileService;
import com.pulseflow.profile.service.UserPreferenceService;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.LongStream;

public final class Bench {
    static final long BASE_USER = 4_000_000;
    static final int PAGE = 500;
    static final List<String> METRICS =
            List.of(BehaviorWindow.ACTIVE_DAYS, BehaviorWindow.ORDER_COUNT, BehaviorWindow.SPEND);
    static final Set<String> CACHE_FIELDS = Set.of("active_days_7d", "order_count_30d", "spend_30d", "calculated_at");
    static final String RAW_WINDOWS = """
            WITH additive AS (
                SELECT user_id,
                       COUNT(DISTINCT CASE WHEN event_type IN ('CONTENT_VIEW','ADD_CART') THEN DATE(effective_event_time) END)
                           AS active_days,
                       SUM(CASE WHEN event_type = 'ORDER_PAID'
                                THEN COALESCE(CAST(properties->>'$.price' AS DECIMAL(12,2)),0) ELSE 0 END) AS spend
                FROM user_event
                WHERE effective_event_time >= :start AND effective_event_time < :end AND user_id IN (:ids)
                  AND (event_type = 'ORDER_PAID' OR
                      (effective_event_time >= :activity AND event_type IN ('CONTENT_VIEW','ADD_CART')))
                GROUP BY user_id
            )
            SELECT user_id, 'active_days_7d' AS metric_type, active_days AS metric_value FROM additive
            UNION ALL SELECT user_id, 'spend_30d', spend FROM additive
            UNION ALL SELECT e.user_id, 'order_count_30d',
                   COUNT(DISTINCT IF(e.paid_order_id IS NULL,
                       CONCAT('event:',e.event_id), CONCAT('order:',e.paid_order_id)))
            FROM user_event e
            WHERE e.event_type='ORDER_PAID' AND e.user_id IN (:ids)
              AND e.effective_event_time >= :start AND e.effective_event_time < :end
              AND (e.paid_order_id IS NULL OR NOT EXISTS (
                    SELECT 1 FROM user_event earlier WHERE earlier.user_id=e.user_id
                      AND earlier.paid_order_id=e.paid_order_id AND earlier.effective_event_time < :start))
            GROUP BY e.user_id
            """;

    final ConfigurableApplicationContext ctx;
    final JdbcTemplate jdbc;
    final NamedParameterJdbcTemplate named;
    final DailyMetricJob daily;
    final WindowMetricJob windows;
    final UserBehaviorSummaryMapper summaries;
    final UserTagMapper tags;
    final ProfileService profiles;
    final RedissonClient redis;
    final StringRedisTemplate redisTemplate;
    final ObjectMapper json;
    final boolean sqlCpuAvailable;

    Bench(ConfigurableApplicationContext ctx) {
        this.ctx = ctx;
        jdbc = ctx.getBean(JdbcTemplate.class);
        named = new NamedParameterJdbcTemplate(jdbc);
        daily = ctx.getBean(DailyMetricJob.class);
        windows = ctx.getBean(WindowMetricJob.class);
        summaries = ctx.getBean(UserBehaviorSummaryMapper.class);
        tags = ctx.getBean(UserTagMapper.class);
        profiles = ctx.getBean(ProfileService.class);
        redis = ctx.getBean(RedissonClient.class);
        redisTemplate = ctx.getBean(StringRedisTemplate.class);
        json = ctx.getBean(ObjectMapper.class);
        sqlCpuAvailable = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='performance_schema'
                  AND table_name='events_statements_summary_by_digest' AND column_name='SUM_CPU_TIME'
                """, Integer.class) == 1;
    }

    public static void main(String[] args) {
        try (var ctx = SpringApplication.run(PulseFlowApplication.class, "--server.port=0",
                "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
            Bench bench = new Bench(ctx);
            bench.check("pulseflow_test".equals(bench.jdbc.queryForObject("SELECT DATABASE()", String.class)),
                    "Unexpected test schema");
            switch (args[0]) {
                case "init" -> bench.emit("init", "flyway", bench.jdbc.queryForList(
                        "SELECT version,success FROM flyway_schema_history ORDER BY installed_rank"));
                case "aggregate" -> bench.aggregate(Integer.parseInt(args[1]), LocalDate.parse(args[2]));
                case "cache" -> bench.cache();
                case "reliability" -> new CacheChecks(bench).run();
                default -> throw new IllegalArgumentException("Unknown benchmark mode " + args[0]);
            }
        } catch (Exception failure) {
            failure.printStackTrace();
            System.exit(1);
        }
        // The standalone runner must exit even if library threads outlive the closed Spring context.
        System.exit(0);
    }

    void emit(String event, Object... fields) {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("event", event);
            data.put("epoch_ms", System.currentTimeMillis());
            for (int i = 0; i < fields.length; i += 2) {
                data.put((String) fields[i], fields[i+1]);
            }
            System.out.println("BENCH " + json.writeValueAsString(data));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot write benchmark evidence", e);
        }
    }

    void check(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    static double ms(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000.0;
    }

    private Map<String, SqlSample> sqlCounters() {
        Map<String, SqlSample> counters = new HashMap<>();
        jdbc.query("""
                SELECT DIGEST, DIGEST_TEXT, COUNT_STAR, SUM_TIMER_WAIT, SUM_ROWS_EXAMINED, SUM_ROWS_SENT, %s
                FROM performance_schema.events_statements_summary_by_digest
                WHERE SCHEMA_NAME='pulseflow_test' AND DIGEST IS NOT NULL
                  AND DIGEST_TEXT NOT LIKE '%%performance_schema%%'
                  AND REGEXP_LIKE(DIGEST_TEXT,
                    'user_event|user_profile|user_metric_daily|user_metric_hourly|user_behavior_summary|user_metric_job_day','i')
                """.formatted(sqlCpuAvailable ? "SUM_CPU_TIME" : "0"), rs -> {
            counters.put(rs.getString(1), new SqlSample(rs.getString(2), rs.getLong(3),
                    rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7)));
        });
        return counters;
    }

    private long mysqlInstrumentedBytes() {
        return jdbc.queryForObject("SELECT SUM(CURRENT_NUMBER_OF_BYTES_USED) "
                + "FROM performance_schema.memory_summary_global_by_event_name", Long.class);
    }

    private Map<String, Long> globalCounters() {
        var values = new LinkedHashMap<String, Long>();
        jdbc.query("""
                SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_buffer_pool_reads',
                    'Innodb_buffer_pool_read_requests','Created_tmp_disk_tables','Innodb_row_lock_waits')
                """, rs -> {
            values.put(rs.getString(1), rs.getLong(2));
        });
        return values;
    }

    private record SqlSample(String statement, long calls, long picoseconds, long examined, long sent, long cpuPs) {}

    <T> T measure(String phase, String group, int size, int repeat, Supplier<T> work) {
        Map<String, SqlSample> prior = sqlCounters();
        long memoryBefore = mysqlInstrumentedBytes();
        Map<String, Long> statusBefore = globalCounters();
        long start = System.currentTimeMillis();
        long nano = System.nanoTime();
        T result = work.get();
        double wall = ms(nano);
        long end = System.currentTimeMillis();
        var delta = new ArrayList<Map<String, Object>>();
        sqlCounters().forEach((key, current) -> {
            SqlSample before = prior.getOrDefault(key, new SqlSample("", 0L, 0L, 0L, 0L, 0L));
            if (current.calls() > before.calls()) {
                delta.add(Map.of("statement", current.statement(), "calls", current.calls() - before.calls(),
                        "sql_ms", (current.picoseconds() - before.picoseconds()) / 1e9,
                        "statement_cpu_ms", (current.cpuPs() - before.cpuPs()) / 1e9,
                        "rows_examined", current.examined() - before.examined(),
                        "rows_sent", current.sent() - before.sent()));
            }
        });
        Map<String, Long> statusDelta = globalCounters();
        statusDelta.replaceAll((name, value) -> value - statusBefore.get(name));
        emit("sql_phase", "phase", phase, "group", group, "size", size, "repeat", repeat,
                "wall_ms", wall, "start_ms", start, "end_ms", end, "statements", delta,
                "mysql_status_delta", statusDelta,
                "mysql_instrumented_bytes_before", memoryBefore, "mysql_instrumented_bytes_after", mysqlInstrumentedBytes());
        return result;
    }

    static List<Long> ids(long first, int size) {
        return LongStream.range(first, first + size).boxed().toList();
    }

    static List<List<Long>> pages(List<Long> users) {
        var pages = new ArrayList<List<Long>>();
        for (int i = 0; i < users.size(); i += PAGE) {
            pages.add(users.subList(i, Math.min(i+PAGE, users.size())));
        }
        return pages;
    }

    private void put(Map<Long, Map<String, BigDecimal>> map, long user, String metric, BigDecimal value) {
        map.computeIfAbsent(user, ignored -> new HashMap<>()).put(metric, value.stripTrailingZeros());
    }

    private void addRows(Map<Long, Map<String, BigDecimal>> map, List<UserBehaviorSummary> rows) {
        rows.forEach(row -> put(map, row.getUserId(), row.getMetricType(), row.getMetricValue()));
    }

    private Map<Long, Map<String, BigDecimal>> aggregatePath(List<Long> users, LocalDate day, boolean raw) {
        var window = new BehaviorWindow(day);
        var output = new LinkedHashMap<Long, Map<String, BigDecimal>>();
        for (List<Long> page : pages(users)) {
            if (raw) {
                var params = Map.of("ids", page, "start", window.purchaseStart(), "activity", window.activityStart(),
                        "end", window.endExclusive());
                named.query(RAW_WINDOWS, params, rs -> {
                    put(output, rs.getLong("user_id"), rs.getString("metric_type"), rs.getBigDecimal("metric_value"));
                });
            } else {
                addRows(output, summaries.calculateWindows(page, window.purchaseStart(), window.activityStart(),
                        day.atStartOfDay(), window.endExclusive()));
            }
        }
        for (long id : users) {
            Map<String, BigDecimal> row = output.computeIfAbsent(id, ignored -> new HashMap<>());
            METRICS.forEach(key -> row.putIfAbsent(key, BigDecimal.ZERO));
        }
        return output;
    }

    private String digest(Map<Long, Map<String, BigDecimal>> snapshot) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            new TreeMap<>(snapshot).forEach((id, fields) -> {
                String line = id + "," + String.join(",", METRICS.stream()
                        .map(key -> fields.get(key).toPlainString()).toList()) + "\n";
                digest.update(line.getBytes(StandardCharsets.UTF_8));
            });
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    WindowMetricJob job(UserBehaviorSummaryMapper mapper, ProfileService reader) {
        return new WindowMetricJob(mapper, ctx.getBean(UserMetricDailyMapper.class), ctx.getBean(UserProfileMapper.class),
                reader, ctx.getBean(PlatformTransactionManager.class));
    }

    void aggregate(int size, LocalDate anchor) {
        var users = ids(BASE_USER + 1, size);
        check(jdbc.queryForObject("SELECT COUNT(*) FROM user_profile", Integer.class) == size, "Wrong candidate size");
        check(LocalDate.now().equals(anchor), "Fixture business date and process date differ");
        jdbc.execute("TRUNCATE TABLE user_metric_daily");
        jdbc.execute("TRUNCATE TABLE user_behavior_summary");
        jdbc.update("DELETE FROM user_metric_job_day");
        for (int rep = 1; rep <= 3; rep++) {
            measure("daily_job", "job", size, rep, () -> {
                daily.rebuildRecentDays(anchor);
                return null;
            });
        }
        aggregatePath(users.subList(0, PAGE), anchor, true);
        aggregatePath(users.subList(0, PAGE), anchor, false);
        long mismatches = 0;
        Map<Long, Map<String, BigDecimal>> reference = Map.of();
        for (int rep = 1; rep <= 3; rep++) {
            boolean rawFirst = rep % 2 == 1;
            var first = measure("aggregate", rawFirst ? "A_raw" : "B_buckets", size, rep,
                    () -> aggregatePath(users, anchor, rawFirst));
            var second = measure("aggregate", rawFirst ? "B_buckets" : "A_raw", size, rep,
                    () -> aggregatePath(users, anchor, !rawFirst));
            long different = users.stream().filter(id -> !first.get(id).equals(second.get(id))).count();
            mismatches += different;
            reference = rawFirst ? first : second;
            emit("aggregate_compare", "size", size, "repeat", rep, "mismatched_users", different,
                    "a_sha256", digest(rawFirst ? first : second), "b_sha256", digest(rawFirst ? second : first),
                    "zero_users", reference.values().stream().filter(v -> v.values().stream()
                            .allMatch(n -> n.signum() == 0)).count());
        }
        var sync = new ArrayList<Double>();
        var instrumented = new ProfileService(redis, summaries, tags, 600, 900) {
            @Override
            public void cacheWindowMetrics(Map<Long, Map<String, BigDecimal>> metrics, LocalDateTime calculatedAt) {
                long start = System.nanoTime();
                super.cacheWindowMetrics(metrics, calculatedAt);
                sync.add(ms(start));
            }
        };
        for (int rep = 1; rep <= 3; rep++) {
            sync.clear();
            var now = LocalDateTime.now().withNano(0);
            measure("window_job", "job", size, rep, () -> {
                job(summaries, instrumented).calculate(now);
                return null;
            });
            Map<Long, Map<String, BigDecimal>> stored = new HashMap<>();
            jdbc.query("SELECT user_id, metric_type, metric_value FROM user_behavior_summary", rs -> {
                put(stored, rs.getLong(1), rs.getString(2), rs.getBigDecimal(3));
            });
            boolean same = reference.equals(stored);
            long cached = redis.getKeys().countExists(users.stream().map(Bench::key).toArray(String[]::new));
            emit("window_verify", "size", size, "repeat", rep, "same_as_raw", same, "sha256", digest(stored),
                    "stored_users", stored.size(), "cached", cached, "sync_ms_by_page", sync,
                    "redis_bytes", redisMemory());
            if (!same || cached != size) mismatches++;
        }
        check(mismatches == 0, "Raw, aggregated, stored or cached results differ");
    }

    private long redisMemory() {
        return Long.parseLong(redisTemplate.execute((RedisCallback<String>) connection ->
                connection.serverCommands().info("memory").getProperty("used_memory")));
    }

    static String key(long id) {
        return "user:window:" + id;
    }

    RMap<String, String> hash(long id) {
        return redis.getMap(key(id), StringCodec.INSTANCE);
    }

    void clear(List<Long> ids) {
        if (!ids.isEmpty()) redis.getKeys().delete(ids.stream().map(Bench::key).toArray(String[]::new));
    }

    static UserBehaviorSummaryMapper proxy(UserBehaviorSummaryMapper real,
                                           BiFunction<String, Object[], Runnable> before) {
        return (UserBehaviorSummaryMapper) Proxy.newProxyInstance(UserBehaviorSummaryMapper.class.getClassLoader(),
                new Class<?>[]{ UserBehaviorSummaryMapper.class }, (ignored, method, args) -> {
                    Runnable after = before.apply(method.getName(), args);
                    try {
                        Object result = method.invoke(real, args);
                        if (after != null) after.run();
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private enum Mode { A, B, C, D }

    private static final class Lookup {
        int requested;
        int mysqlUsers;
        int mysqlQueries;
        double lookupMs;
    }

    private Map<Long, Map<String, BigDecimal>> lookup(Mode mode, List<Long> users, LocalDateTime now, Lookup trace) {
        long start = System.nanoTime();
        trace.requested += users.size();
        var observed = proxy(summaries, (method, arguments) -> {
            if ("selectFreshWindows".equals(method)) {
                trace.mysqlQueries++;
                trace.mysqlUsers += ((List<?>) arguments[0]).size();
            }
            return null;
        });
        Map<Long, Map<String, BigDecimal>> result = new HashMap<>();
        LocalDateTime earliest = now.minusSeconds(900);
        switch (mode) {
            case A -> users.forEach(id -> addRows(result, observed.selectFreshWindows(List.of(id), earliest, now)));
            case B -> pages(users).forEach(page -> addRows(result, observed.selectFreshWindows(page, earliest, now)));
            case C -> {
                for (long user : users) {
                    var fields = hash(user).getAll(CACHE_FIELDS);
                    if (!fields.keySet().containsAll(CACHE_FIELDS)) continue;
                    LocalDateTime time = LocalDateTime.parse(fields.get("calculated_at"));
                    if (!time.isBefore(earliest) && !time.isAfter(now)) {
                        METRICS.forEach(key -> put(result, user, key, new BigDecimal(fields.get(key))));
                    }
                }
            }
            case D -> result.putAll(new ProfileService(redis, observed, tags, 600, 900)
                    .requireWindowMetrics(users, now));
        }
        trace.lookupMs += ms(start);
        return result;
    }

    private boolean equal(Map<Long, Map<String, BigDecimal>> a, Map<Long, Map<String, BigDecimal>> b) {
        if (!a.keySet().equals(b.keySet())) return false;
        return a.entrySet().stream().allMatch(entry -> METRICS.stream().allMatch(metric ->
                entry.getValue().get(metric).compareTo(b.get(entry.getKey()).get(metric)) == 0));
    }

    private void querySample(Mode mode, String scenario, List<Long> users, int repeat,
                             Map<Long, Map<String, BigDecimal>> reference) {
        var trace = new Lookup();
        var snapshot = lookup(mode, users, LocalDateTime.now(), trace);
        boolean same = equal(reference, snapshot);
        int misses = mode == Mode.C ? users.size() - snapshot.size() : trace.mysqlUsers;
        emit("query_sample", "group", mode, "scenario", scenario, "size", users.size(), "repeat", repeat,
                "lookup_ms", trace.lookupMs, "mysql_queries", trace.mysqlQueries, "mysql_users", trace.mysqlUsers,
                "actual_cache_hits", mode == Mode.C || mode == Mode.D ? users.size() - misses : null,
                "expected_size", users.size(), "same", same);
        check(same, mode + " changed the selected window values in " + scenario);
    }

    void queryDuringOutage(List<Long> users, LocalDateTime now) {
        var reference = lookup(Mode.B, users, now, new Lookup());
        measure("cache_outage", "D", users.size(), 1, () -> {
            querySample(Mode.D, "redis_down", users, 1, reference);
            return null;
        });
    }

    static CampaignDsl audienceDsl() {
        return CampaignDsl.builder().audience(AudienceGroup.builder().logic("AND").conditions(List.of(
                AudienceCondition.builder().field("activeDays7d").operator("GTE").valueType("INTEGER").value(2).build(),
                AudienceCondition.builder().field("orderCount30d").operator("EQ").valueType("INTEGER").value(0).build()
        )).build()).build();
    }

    private SqlAudiencePreviewService preview(Mode mode, Lookup trace) {
        var measured = new ProfileService(redis, summaries, tags, 600, 900) {
            @Override
            public Map<Long, Map<String, BigDecimal>> requireWindowMetrics(List<Long> users, LocalDateTime now) {
                return lookup(mode, users, now, trace);
            }
        };
        var decisions = new DecisionEngine(ctx.getBean(CampaignMapper.class), ctx.getBean(CampaignRuleMapper.class),
                measured, ctx.getBean(DeliveryService.class), ctx.getBean(DelayedTaskManager.class),
                ctx.getBean(UserPreferenceService.class), ctx.getBean(UserEventMapper.class));
        return new SqlAudiencePreviewService(ctx.getBean(UserProfileMapper.class),
                ctx.getBean(CampaignFieldRegistry.class), ctx.getBean(DslToRuleConverter.class), decisions);
    }

    private void audienceSample(List<Long> expected, int size, int repetition, Mode mode, String scenario) {
        var trace = new Lookup();
        var preview = preview(mode, trace);
        var dsl = audienceDsl();
        var matched = measure("full_audience", mode.name() + "_" + scenario, size, repetition,
                () -> preview.previewUserIds(dsl, size));
        emit("audience_sample", "group", mode, "size", size, "scenario", scenario, "repeat", repetition,
                "lookup_ms", trace.lookupMs, "candidates", trace.requested, "matched", matched.size(),
                "mysql_queries", trace.mysqlQueries, "mysql_users", trace.mysqlUsers,
                "actual_cache_hits", mode == Mode.D ? trace.requested - trace.mysqlUsers : null,
                "same", expected.equals(matched));
        check(expected.equals(matched), "Full audience users differ");
    }

    private void repeatedAudience(List<Long> expected, int size) {
        for (int repetition = 1; repetition <= 20; repetition++) {
            for (Mode mode : repetition % 2 == 0 ? List.of(Mode.D, Mode.B) : List.of(Mode.B, Mode.D)) {
                audienceSample(expected, size, repetition, mode, "repeated");
            }
        }
        var candidates = ids(BASE_USER + 1, size);
        for (String scenario : List.of("half", "cold")) {
            for (int repetition = 1; repetition <= 3; repetition++) {
                // Evict alternating users so each 500-user page has to query MySQL in the half-hit case.
                List<Long> evict = scenario.equals("cold") ? candidates
                        : candidates.stream().filter(user -> user % 2 == 0).toList();
                clear(evict);
                audienceSample(expected, size, repetition, Mode.D, scenario);
            }
        }
    }

    void cache() {
        int size = jdbc.queryForObject("SELECT COUNT(*) FROM user_profile", Integer.class);
        check(size == 10_000, "Cache experiment expects the 10k-account fixture");
        windows.calculate(LocalDateTime.now());
        emit("redis_memory", "stage", "after_active_refresh", "bytes", redisMemory());
        for (int batch : List.of(100, 500, 1000)) {
            List<Long> users = ids(BASE_USER + 1, batch);
            var reference = lookup(Mode.B, users, LocalDateTime.now(), new Lookup());
            for (Mode mode : Mode.values()) querySample(mode, "warmup", users, 0, reference);
            // The two real engineering alternatives alternate to reduce ordering bias.
            for (int round = 1; round <= 100; round++) {
                int repeat = round;
                for (Mode mode : round % 2 == 0 ? List.of(Mode.D, Mode.B) : List.of(Mode.B, Mode.D)) {
                    measure("cache_lookup", mode + "_full", batch, repeat, () -> {
                        querySample(mode, "full", users, repeat, reference);
                        return null;
                    });
                }
            }
            for (var mode : List.of(Mode.A, Mode.C, Mode.D)) {
                for (String scenario : mode == Mode.D ? List.of("half", "cold") : List.of("full")) {
                    measure("cache_series", mode + "_" + scenario, batch, 0, () -> {
                        var evict = scenario.equals("half")
                                ? users.stream().filter(id -> id % 2 == 0).toList() : users;
                        for (int repeat = 1; repeat <= 100; repeat++) {
                            if (!scenario.equals("full")) clear(evict);
                            querySample(mode, scenario, users, repeat, reference);
                        }
                        return null;
                    });
                }
            }
        }
        windows.calculate(LocalDateTime.now());
        var expected = preview(Mode.B, new Lookup()).previewUserIds(audienceDsl(), size);
        repeatedAudience(expected, size);
        var baselines = new HashMap<Integer, Map<Long, Map<String, BigDecimal>>>();
        for (int batch : List.of(100, 500, 1000)) {
            baselines.put(batch, lookup(Mode.B, ids(BASE_USER + 1, batch), LocalDateTime.now(), new Lookup()));
        }
        long start = System.nanoTime();
        var refresh = CompletableFuture.runAsync(windows::execute).orTimeout(300, TimeUnit.SECONDS);
        int round = 0;
        while (!refresh.isDone()) {
            for (int batch : List.of(100, 500, 1000)) {
                if (refresh.isDone()) break;
                for (Mode mode : List.of(Mode.D, Mode.B)) {
                    if (refresh.isDone()) break;
                    querySample(mode, "concurrent_refresh", ids(BASE_USER + 1, batch), ++round, baselines.get(batch));
                }
            }
        }
        refresh.join();
        emit("concurrent_refresh", "samples_started_before_completion", round, "elapsed_ms", ms(start),
                "final_redis_bytes", redisMemory());
    }
}
