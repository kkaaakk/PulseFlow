package phase24;

import com.pulseflow.boot.PulseFlowApplication;
import com.pulseflow.campaign.config.CampaignConfig;
import com.pulseflow.campaign.config.CampaignConfigProperties;
import com.pulseflow.campaign.config.CampaignConfigService;
import com.pulseflow.campaign.config.CampaignConfigWriter;
import com.pulseflow.campaign.config.CampaignRead;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Statistic;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import org.HdrHistogram.Histogram;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** Loaded from the experiment's class directory by PropertiesLauncher. */
@Configuration(proxyBeanMethods = false)
public class BenchMain {
    private static final String DECISION = "pulseflow.campaign.decision";
    private static final String RAW_TOPIC = "pulseflow.raw.events";
    private static final long MS = 1_000_000;

    public static void main(String[] args) {
        new SpringApplication(PulseFlowApplication.class, BenchMain.class).run(args);
    }

    @Bean
    MeterRegistryCustomizer<MeterRegistry> decisionHistogram() {
        // Fixed cumulative upper bounds, with approximately 6% spacing and a single 12h expiry window.
        var bounds = new ArrayList<Double>();
        for (double ns = 5_000; ns < 60_000_000_000L; ns *= 1.06) bounds.add(Math.ceil(ns));
        bounds.add(60_000_000_000.0);
        double[] objectives = bounds.stream().mapToDouble(Double::doubleValue).toArray();
        var distribution = DistributionStatisticConfig.builder().expiry(Duration.ofHours(12)).bufferLength(1)
                .serviceLevelObjectives(objectives).build();
        return registry -> registry.config().meterFilter(new MeterFilter() {
            @Override
            public DistributionStatisticConfig configure(io.micrometer.core.instrument.Meter.Id id,
                                                          DistributionStatisticConfig defaults) {
                return DECISION.equals(id.getName()) ? distribution.merge(defaults) : defaults;
            }
        });
    }

    @Bean
    static ListenerTimes listenerTimes() {
        return new ListenerTimes();
    }

    @Bean
    static BeanPostProcessor instrumentListener(ListenerTimes listener, Environment env) {
        boolean consume = env.getProperty("phase24.consume", Boolean.class, false);
        return new BeanPostProcessor() {
            @Override
            @SuppressWarnings("unchecked")
            public Object postProcessBeforeInitialization(Object bean, String name) {
                if ("kafkaListenerContainerFactory".equals(name)) {
                    var factory = (ConcurrentKafkaListenerContainerFactory<String, String>) bean;
                    factory.setAutoStartup(consume);
                    if (consume) factory.setRecordInterceptor(listener);
                }
                return bean;
            }
        };
    }

    @Bean
    ApplicationListener<ApplicationReadyEvent> readiness(Probe probe) {
        return event -> probe.ready.set(true);
    }

    static final class ListenerTimes implements RecordInterceptor<String, String> {
        private volatile Window window = new Window();

        @Override
        public ConsumerRecord<String, String> intercept(ConsumerRecord<String, String> record,
                                                        Consumer<String, String> consumer) {
            if (RAW_TOPIC.equals(record.topic())) window.first.accumulateAndGet(System.nanoTime(), Math::min);
            return record;
        }

        @Override
        public void success(ConsumerRecord<String, String> record, Consumer<String, String> consumer) {
            if (!RAW_TOPIC.equals(record.topic())) return;
            Window current = window;
            current.last.accumulateAndGet(System.nanoTime(), Math::max);
            current.completed.increment();
        }

        @Override
        public void failure(ConsumerRecord<String, String> record, Exception exception,
                            Consumer<String, String> consumer) {
            if (RAW_TOPIC.equals(record.topic())) window.failures.increment();
        }

        Map<String, Long> snapshot() {
            Window current = window;
            long last = current.last.get();
            return Map.of("completed", current.completed.sum(), "failures", current.failures.sum(),
                    "elapsed_ns", last == Long.MIN_VALUE ? 0L : last - current.first.get());
        }

        static final class Window {
            final AtomicLong first = new AtomicLong(Long.MAX_VALUE);
            final AtomicLong last = new AtomicLong(Long.MIN_VALUE);
            final LongAdder completed = new LongAdder();
            final LongAdder failures = new LongAdder();
        }
    }

    @RestController
    @RequestMapping("/phase24")
    static final class Probe {
        private static final List<String> METERS = List.of("pulseflow.campaign.config.mysql.queries",
                "pulseflow.campaign.config.redis.reads", "pulseflow.campaign.config.read", DECISION,
                "cache.gets", "cache.evictions", "hikaricp.connections.active", "hikaricp.connections.pending",
                "hikaricp.connections.max", "hikaricp.connections.acquire", "hikaricp.connections.timeout");

        private final CampaignRead reader;
        private final CampaignConfigWriter writer;
        private final CampaignConfigProperties config;
        private final MeterRegistry meters;
        private final ListenerTimes listener;
        private final AtomicBoolean ready = new AtomicBoolean();
        private final String process = UUID.randomUUID().toString();

        Probe(CampaignConfigService service, PlatformTransactionManager transactions, ApplicationContext context,
              CampaignConfigWriter writer, CampaignConfigProperties config, MeterRegistry meters, ListenerTimes listener) {
            this.reader = new CampaignRead(service, transactions, context);
            this.writer = writer;
            this.config = config;
            this.meters = meters;
            this.listener = listener;
        }

        @GetMapping("/state")
        Map<String, Object> state(@RequestParam(defaultValue = "false") boolean histogram) {
            Map<String, Double> values = new LinkedHashMap<>();
            for (var name : METERS) {
                for (var meter : meters.find(name).meters()) {
                    String key = name;
                    for (String tag : List.of("stage", "statement", "result")) {
                        String value = meter.getId().getTag(tag);
                        if (value != null) key += ":" + value;
                    }
                    if (name.startsWith("cache.") && !"campaign.config".equals(meter.getId().getTag("cache"))) continue;
                    for (var measurement : meter.measure()) {
                        if (measurement.getStatistic() == Statistic.MAX) continue;
                        values.put(key + "." + measurement.getStatistic().getTagValueRepresentation(), measurement.getValue());
                    }
                }
            }
            var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            var gc = ManagementFactory.getGarbageCollectorMXBeans();
            var result = new LinkedHashMap<String, Object>();
            result.put("mode", config.configMode());
            result.put("local_ttl_ms", config.localTtl().toMillis());
            result.put("redis_ttl_ms", config.redisTtl().toMillis());
            result.put("process", process);
            result.put("ready", ready.get());
            result.put("meters", values);
            result.put("listener", listener.snapshot());
            result.put("heap_used_bytes", heap.getUsed());
            result.put("heap_committed_bytes", heap.getCommitted());
            result.put("heap_max_bytes", heap.getMax());
            result.put("gc_count", gc.stream().mapToLong(b -> Math.max(0, b.getCollectionCount())).sum());
            result.put("gc_ms", gc.stream().mapToLong(b -> Math.max(0, b.getCollectionTime())).sum());
            if (histogram) {
                var buckets = meters.get(DECISION).timer().takeSnapshot().histogramCounts();
                result.put("decision_buckets_ms", Arrays.stream(buckets)
                        .map(b -> new double[]{b.bucket(TimeUnit.MILLISECONDS), b.count()}).toList());
            }
            return result;
        }

        @PostMapping("/reset-listener")
        void resetListener() {
            listener.window = new ListenerTimes.Window();
        }

        @PostMapping("/clear")
        void clear() {
            reader.clear();
        }

        @GetMapping("/signature")
        Map<String, Object> signature(@RequestParam String type) {
            var configuration = reader.read(type);
            return Map.of("candidates", configuration.candidates(), "events", signature(configuration.events()),
                    "delayed", signature(configuration.delayed()));
        }

        private List<Map<String, Object>> signature(List<CampaignConfig> configurations) {
            return configurations.stream().sorted(Comparator.comparing(c -> c.campaign().getId())).map(c -> {
                var campaign = c.campaign();
                Map<String, Object> fields = new LinkedHashMap<>();
                fields.put("id", campaign.getId());
                fields.put("name", campaign.getName());
                fields.put("type", campaign.getTriggerType());
                fields.put("types", campaign.getEventTypes());
                fields.put("status", campaign.getStatus());
                fields.put("start", campaign.getStartTime());
                fields.put("end", campaign.getEndTime());
                fields.put("channel", campaign.getChannel());
                fields.put("message", campaign.getMessageTemplate());
                fields.put("daily", campaign.getUserDailyLimit());
                fields.put("weekly", campaign.getCampaignWeeklyLimit());
                fields.put("delay", campaign.getDelaySeconds());
                fields.put("rules", c.rules().stream().map(r -> List.of(r.getId(), r.getRuleName(),
                        r.getRuleType(), r.getPriority(), r.getEnabled(), r.getRuleConfig())).toList());
                return fields;
            }).toList();
        }

        @PostMapping("/rule")
        Map<String, Object> rule(@RequestParam long id, @RequestParam boolean enabled) {
            long start = System.currentTimeMillis();
            boolean changed = writer.setRuleEnabled(id, enabled);
            return Map.of("started_ms", start, "returned_ms", System.currentTimeMillis(), "changed", changed);
        }

        @GetMapping("/observe-rule")
        Map<String, Object> observeRule(@RequestParam long id, @RequestParam long campaign) throws InterruptedException {
            Histogram histogram = new Histogram(3);
            long started = System.nanoTime();
            long observed;
            boolean absent;
            do {
                long begin = System.nanoTime();
                var config = reader.read("CONTENT_VIEW");
                observed = System.currentTimeMillis();
                histogram.recordValue(System.nanoTime() - begin);
                var activity = config.events().stream().filter(c -> c.campaign().getId() == campaign).findFirst().orElseThrow();
                absent = activity.rules().stream().noneMatch(rule -> rule.getId() == id);
                if (!absent) Thread.sleep(20);
            } while (!absent && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(7));
            return Map.of("seen_new_rule_set", absent, "observed_ms", observed, "latency", stats(histogram));
        }

        @PostMapping("/read")
        Map<String, Object> read(@RequestParam int threads, @RequestParam(defaultValue = "0") int millis,
                                 @RequestParam(defaultValue = "0") int operations,
                                 @RequestParam(defaultValue = "CONTENT_VIEW,ADD_CART,ORDER_PAID") String events,
                                 @RequestParam(defaultValue = "0") long startAt) throws Exception {
            if (threads < 1 || threads > 64 || millis < 0 || millis > 180_000 || operations < 0
                    || (millis == 0) == (operations == 0)) throw new IllegalArgumentException("Invalid workload");
            String[] types = events.split(",");
            var workers = Executors.newFixedThreadPool(threads);
            var primed = new CountDownLatch(threads);
            var begin = new CountDownLatch(1);
            var deadline = new AtomicLong();
            List<Future<WorkerResult>> tasks = new ArrayList<>();
            try {
                for (int i = 0; i < threads; i++) {
                    int offset = i;
                    tasks.add(workers.submit(() -> work(types, offset, operations, millis, primed, begin, deadline)));
                }
                if (!primed.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Workers are not ready");
                long wait = startAt - System.currentTimeMillis();
                if (wait > 0) Thread.sleep(wait);
                long wall = System.currentTimeMillis();
                long start = System.nanoTime();
                deadline.set(start + millis * MS);
                begin.countDown();
                Histogram success = new Histogram(3);
                Histogram failure = new Histogram(3);
                List<String> errors = new ArrayList<>();
                var windows = new LatencyWindows(millis);
                long end = start;
                long configurations = 0;
                for (var task : tasks) {
                    var result = task.get();
                    success.add(result.success());
                    failure.add(result.failure());
                    errors.addAll(result.errors());
                    windows.add(result.windows());
                    configurations += result.configurations();
                    end = Math.max(end, result.end());
                }
                return Map.of("success", stats(success), "failure", stats(failure), "errors", errors,
                        "requested_ms", millis, "start_epoch_ms", wall, "elapsed_ns", end - start,
                        "configurations", configurations, "threads", threads, "latency_windows", windows.summary());
            } finally {
                workers.shutdownNow();
            }
        }

        private WorkerResult work(String[] types, int offset, int operations, int millis, CountDownLatch ready,
                                  CountDownLatch begin, AtomicLong deadline) throws InterruptedException {
            var success = new Histogram(3);
            var failure = new Histogram(3);
            var errors = new ArrayList<String>();
            var windows = new LatencyWindows(millis);
            long configurations = 0;
            long sequence = offset;
            int completed = 0;
            ready.countDown();
            begin.await();
            long origin = deadline.get() - millis * MS;
            long finished = System.nanoTime();
            while (operations > 0 ? completed < operations : finished < deadline.get()) {
                long started = System.nanoTime();
                try {
                    var value = reader.read(types[(int) (sequence++ % types.length)]);
                    configurations += value.events().size() + value.delayed().size();
                    finished = System.nanoTime();
                    success.recordValue(finished - started);
                    windows.record(started - origin, finished - started);
                } catch (RuntimeException e) {
                    finished = System.nanoTime();
                    failure.recordValue(finished - started);
                    if (errors.size() < 3) errors.add(e.toString());
                }
                completed++;
            }
            return new WorkerResult(success, failure, errors, configurations, finished, windows);
        }
    }

    private static final class LatencyWindows {
        private final long[][] bins;

        LatencyWindows(int millis) {
            bins = new long[millis >= 12_000 ? (millis + 999) / 1000 : 0][1024];
        }

        void record(long offset, long value) {
            if (bins.length == 0) return;
            int second = (int) (offset / 1_000_000_000L);
            if (second >= bins.length) return;
            // Sixteen subdivisions per power of two. Use the upper bound for each percentile.
            int shift = Math.max(0, 59 - Long.numberOfLeadingZeros(value));
            int bin = (int) (value >>> shift) + shift * 16;
            bins[second][bin]++;
        }

        void add(LatencyWindows window) {
            for (int second = 0; second < bins.length; second++) {
                for (int bin = 0; bin < bins[second].length; bin++) bins[second][bin] += window.bins[second][bin];
            }
        }

        List<Map<String, Long>> summary() {
            var result = new ArrayList<Map<String, Long>>();
            for (int second = 0; second < bins.length; second++) {
                long count = Arrays.stream(bins[second]).sum();
                if (count == 0) continue;
                long target = (long) Math.ceil(count * 0.99);
                long seen = 0;
                int bin = 0;
                while ((seen += bins[second][bin]) < target) bin++;
                int shift = Math.max(0, bin / 16 - 1);
                long upper = ((bin - 16L * shift + 1) << shift) - 1;
                result.add(Map.of("second", (long) second, "n", count, "p99_upper_ns", upper));
            }
            return result;
        }
    }

    private static Map<String, Object> stats(Histogram histogram) {
        var bins = new ArrayList<long[]>();
        for (var entry : histogram.recordedValues()) {
            bins.add(new long[]{entry.getValueIteratedTo(), entry.getCountAtValueIteratedTo()});
        }
        return Map.of("n", histogram.getTotalCount(), "mean_ns", histogram.getMean(),
                "p50_ns", histogram.getValueAtPercentile(50), "p95_ns", histogram.getValueAtPercentile(95),
                "p99_ns", histogram.getValueAtPercentile(99), "histogram_ns", bins);
    }

    private record WorkerResult(Histogram success, Histogram failure, List<String> errors,
                                long configurations, long end, LatencyWindows windows) {}
}
