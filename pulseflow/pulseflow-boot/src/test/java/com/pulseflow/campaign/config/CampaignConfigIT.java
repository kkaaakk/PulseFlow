package com.pulseflow.campaign.config;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.pulseflow.campaign.config.CampaignConfigProperties.Mode;
import com.pulseflow.campaign.decision.DecisionEngine;
import com.pulseflow.campaign.delay.DelayedTaskManager;
import com.pulseflow.campaign.delivery.DeliveryService;
import com.pulseflow.campaign.delivery.DeliveryTaskPublisher;
import com.pulseflow.common.config.MyMetaObjectHandler;
import com.pulseflow.common.enums.CampaignStatus;
import com.pulseflow.common.enums.TriggerType;
import com.pulseflow.common.util.DedupKeyUtil;
import com.pulseflow.common.util.DelayedTaskConstants;
import com.pulseflow.common.util.JsonUtil;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.DeliveryTaskMapper;
import com.pulseflow.profile.service.ProfileService;
import com.pulseflow.profile.service.UserPreferenceService;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.annotation.MapperScan;
import org.redisson.Redisson;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.pulseflow.campaign.config.CampaignConfigCache.KEY_PREFIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;

@EnabledIfEnvironmentVariable(named = "PULSEFLOW_TEST_DOCKER", matches = "true")
@Testcontainers
class CampaignConfigIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("pulseflow_campaign_test").withUsername("test").withPassword("test");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.7.0");

    private static final long USER = 1001;
    private static final LocalDateTime EVENT_TIME = LocalDateTime.of(2026, 1, 8, 12, 0);
    private static final String QUEUE = "delay:pending:" + DelayedTaskConstants.CAMPAIGN_TASK_TYPE;
    private static final String CONFIG_KEY = KEY_PREFIX + "EVENT:ADD_CART";
    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static RedissonClient redis;

    @BeforeAll
    static void connect() {
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        redis = newRedis(null);
    }

    @AfterAll
    static void disconnect() {
        if (redis != null) redis.shutdown();
    }

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM delivery_task");
        jdbc.update("DELETE FROM campaign_rule");
        jdbc.update("DELETE FROM campaign");
        redis.getKeys().deleteByPattern(KEY_PREFIX + "*");
        redis.getKeys().delete(QUEUE);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void sameCandidatesRulesAndTasksAcrossModes(Mode mode) {
        try (var app = instance(mode)) {
            var writer = app.writer();
            Campaign matching = campaign("matching");
            matching.setEventTypes("CONTENT_VIEW,ADD_CART");
            var later = eventRule("later", "category", "books", 20, 1);
            var first = eventRule("first", "source", "web", 1, 1);
            var tied = eventRule("tied", "category", "books", 1, 1);
            writer.createCampaign(matching, List.of(later, first, tied, eventRule("disabled", "source", "other", -1, 0)));
            Campaign disabledOnly = campaign("disabled only");
            writer.createCampaign(disabledOnly, List.of(eventRule("disabled", "source", "other", -1, 0)));
            Campaign noRules = save(writer, campaign("no rules"));
            Campaign mismatch = campaign("mismatch");
            var tag = CampaignRule.builder().ruleName("tag should be skipped").ruleType("PROFILE").priority(10)
                    .ruleConfig("{\"tagName\":\"TAG_NOT_NEEDED\",\"operator\":\"EQ\",\"value\":1}").build();
            writer.createCampaign(mismatch, List.of(tag, eventRule("reject first", "source", "other", 1, 1)));
            var expired = campaign("expired");
            expired.setEndTime(LocalDateTime.now().minusHours(1));
            save(writer, expired);
            var future = campaign("future");
            future.setStartTime(LocalDateTime.now().plusHours(1));
            save(writer, future);
            var paused = campaign("paused");
            paused.setStatus("PAUSED");
            save(writer, paused);
            var otherEvent = campaign("only payment");
            otherEvent.setEventTypes("ORDER_PAID");
            save(writer, otherEvent);
            var scheduled = campaign("scheduled");
            scheduled.setTriggerType(TriggerType.SCHEDULED.name());
            save(writer, scheduled);
            var delayed = campaign("delayed");
            delayed.setTriggerType(TriggerType.DELAYED.name());
            delayed.setDelaySeconds(1800);
            writer.createCampaign(delayed, List.of(eventRule("ignored", "source", "other", 0, 1)));

            var event = event("same-event");
            app.engine().evaluate(event);
            assertThat(app.queries("campaigns")).isEqualTo(mode == Mode.ORIGINAL ? 2 : 1);
            assertThat(app.queries("rules")).isEqualTo(mode == Mode.ORIGINAL ? 4 : 0);
            assertThat(app.queries("join")).isEqualTo(mode == Mode.ORIGINAL ? 0 : 1);
            app.engine().evaluate(event);
            assertThat(jdbc.queryForList("SELECT campaign_id FROM delivery_task WHERE trigger_event_id='same-event'",
                    Long.class)).containsExactlyInAnyOrder(matching.getId(), disabledOnly.getId(), noRules.getId());
            assertThat(jdbc.queryForList("SELECT channel FROM delivery_task", String.class)).containsOnly("IN_APP");
            String delayedId = DedupKeyUtil.forDelayed(delayed.getId(), USER, "sku-1", "same-event");
            var pending = redis.<String>getScoredSortedSet(QUEUE);
            assertThat(pending.readAll()).containsExactly(delayedId);
            assertThat(pending.getScore(delayedId)).isEqualTo((double) EVENT_TIME.plusSeconds(1800)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());

            var candidates = app.configs().eventCandidates("ADD_CART");
            assertThat(candidates).extracting(config -> config.campaign().getId()).containsExactlyInAnyOrder(
                    matching.getId(), disabledOnly.getId(), noRules.getId(), mismatch.getId(), expired.getId(), future.getId());
            var config = candidates.stream().filter(row -> row.campaign().getId().equals(matching.getId()))
                    .findFirst().orElseThrow();
            assertThat(config.campaign()).isEqualTo(app.context().getBean(CampaignMapper.class).selectById(matching.getId()));
            assertThat(app.configs().eventRules(config)).extracting(CampaignRule::getId)
                    .containsExactly(first.getId(), tied.getId(), later.getId());
            assertThat(app.configs().eventRules(config)).extracting(CampaignRule::getRuleConfig)
                    .containsExactly(ruleJson(first.getId()), ruleJson(tied.getId()), ruleJson(later.getId()));
            var emptyRules = candidates.stream().filter(row -> row.campaign().getId().equals(disabledOnly.getId()))
                    .findFirst().orElseThrow();
            assertThat(app.configs().eventRules(emptyRules)).isEmpty();
            assertThat(app.configs().delayedCandidates("ADD_CART")).singleElement()
                    .satisfies(row -> assertThat(row.rules()).isEmpty());
            assertThat(app.configs().eventCandidates("NO_MATCH")).isEmpty();
            assertThat(app.configs().eventCandidates("CONTENT")).isEmpty();
            assertThat(app.configs().eventCandidates("CONTENT_VIEW")).extracting(row -> row.campaign().getId())
                    .containsExactly(matching.getId());
        }
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"CAFFEINE", "REDIS", "MULTI_LEVEL"})
    void cachesEmptyResultsUntilExpiryAndThenReloads(Mode mode) {
        try (var app = instance(mode, "1500ms", "1500ms", null, null)) {
            assertThat(app.configs().eventCandidates("ADD_CART")).isEmpty();
            assertThat(app.configs().eventCandidates("ADD_CART")).isEmpty();
            assertThat(app.queries("join")).isEqualTo(1);
            assertThat(bucket().isExists()).isEqualTo(mode.usesRedisValues());
            if (mode.usesLocalCache()) assertThat(app.localHits()).isEqualTo(1);
            if (mode.usesRedisValues()) {
                assertThat(app.redisReads("miss")).isEqualTo(1);
                assertThat(app.redisReads("hit")).isEqualTo(mode == Mode.REDIS ? 1 : 0);
            }

            // A direct SQL edit deliberately drops the invalidation notification.
            jdbc.update("INSERT INTO campaign(name,trigger_type,event_types,channel,status) "
                    + "VALUES ('after empty','EVENT','ADD_CART','IN_APP','ACTIVE')");
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(app.configs()
                    .eventCandidates("ADD_CART")).hasSize(1));
            assertThat(app.queries("join")).isEqualTo(2);
        }
    }

    @Test
    void l2HitWarmsL1OnlyThroughTheOriginalRedisDeadline() {
        try (var writer = instance(Mode.MULTI_LEVEL, "10s", "2500ms", null, null);
             var peer = instance(Mode.MULTI_LEVEL, "10s", "2500ms", null, null)) {
            var campaign = save(writer.writer(), campaign("original"));
            assertThat(template(writer)).isEqualTo("original");
            await().pollInterval(Duration.ofMillis(40)).atMost(Duration.ofSeconds(4))
                    .until(() -> bucket().remainTimeToLive() > 0 && bucket().remainTimeToLive() < 1000);
            assertThat(template(peer)).isEqualTo("original");
            assertThat(template(peer)).isEqualTo("original");
            assertThat(peer.queries("join")).isZero();
            assertThat(peer.redisReads("hit")).isEqualTo(1);
            assertThat(peer.localHits()).isEqualTo(1);
            jdbc.update("UPDATE campaign SET message_template='fresh' WHERE id=?", campaign.getId());
            await().pollInterval(Duration.ofMillis(40)).atMost(Duration.ofSeconds(3)).until(() -> !bucket().isExists());
            await().atMost(Duration.ofMillis(700)).untilAsserted(() -> assertThat(template(peer)).isEqualTo("fresh"));
            assertThat(peer.queries("join")).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"CAFFEINE", "REDIS", "MULTI_LEVEL"})
    void successfulCampaignAndRuleWritesInvalidateButRollbackKeepsWarmValues(Mode mode) {
        try (var app = instance(mode)) {
            var writer = app.writer();
            assertThat(app.configs().eventCandidates("ADD_CART")).isEmpty();
            var campaign = save(writer, campaign("original"));
            assertThat(template(app)).isEqualTo("original");
            double queriesBeforeRollback = app.queries("join");
            app.transaction().executeWithoutResult(status -> {
                writer.setCampaignStatus(campaign.getId(), CampaignStatus.PAUSED);
                status.setRollbackOnly();
            });
            assertThat(template(app)).isEqualTo("original");
            assertThat(app.queries("join")).isEqualTo(queriesBeforeRollback);

            campaign.setMessageTemplate("changed");
            assertThat(writer.updateCampaign(campaign)).isTrue();
            assertThat(template(app)).isEqualTo("changed");
            var rule = eventRule("new rule", "source", "web", 0, 1);
            rule.setCampaignId(campaign.getId());
            assertThat(writer.createRule(rule)).isTrue();
            assertThat(rules(app)).extracting(CampaignRule::getId).containsExactly(rule.getId());
            rule.setRuleConfig("{\"propertyKey\":\"source\",\"propertyValue\":\"mobile\"}");
            assertThat(writer.updateRule(rule)).isTrue();
            assertThat(rules(app)).extracting(CampaignRule::getRuleConfig).containsExactly(ruleJson(rule.getId()));
            assertThat(writer.setRuleEnabled(rule.getId(), false)).isTrue();
            assertThat(rules(app)).isEmpty();
            assertThat(writer.setRuleEnabled(rule.getId(), true)).isTrue();
            assertThat(rules(app)).hasSize(1);
            assertThat(writer.deleteRule(rule.getId())).isTrue();
            assertThat(rules(app)).isEmpty();
            assertThat(writer.setCampaignStatus(campaign.getId(), CampaignStatus.PAUSED)).isTrue();
            assertThat(app.configs().eventCandidates("ADD_CART")).isEmpty();
            assertThat(writer.setCampaignStatus(campaign.getId(), CampaignStatus.ACTIVE)).isTrue();
            assertThat(template(app)).isEqualTo("changed");
            assertThat(writer.deleteCampaign(campaign.getId())).isTrue();
            assertThat(app.configs().eventCandidates("ADD_CART")).isEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"CAFFEINE", "MULTI_LEVEL"})
    void pubSubInvalidatesIndependentInstancesBeforeTheirLocalTtl(Mode mode) {
        try (var author = instance(mode); var peer = instance(mode)) {
            var campaign = save(author.writer(), campaign("old"));
            assertThat(template(author)).isEqualTo("old");
            assertThat(template(peer)).isEqualTo("old");
            assertThat(bucket().isExists()).isEqualTo(mode == Mode.MULTI_LEVEL);
            campaign.setMessageTemplate("new");
            author.writer().updateCampaign(campaign);
            assertThat(bucket().isExists()).isFalse();
            assertThat(template(author)).isEqualTo("new");
            await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(template(peer)).isEqualTo("new"));
            if (mode == Mode.CAFFEINE) assertThat(bucket().isExists()).isFalse();
        }
    }

    @Test
    void failedBroadcastKeepsCommitAndLocalInvalidationWhilePeerCanMatchUntilTtl() throws Exception {
        denyCommands("no-publish", "-publish");
        try (var author = instance(Mode.CAFFEINE, "2s", "10s", "no-publish", null);
             var peer = instance(Mode.CAFFEINE, "2s", "10s", null, null)) {
            var campaign = save(author.writer(), campaign("about to pause"));
            assertThat(template(author)).isEqualTo("about to pause");
            assertThat(template(peer)).isEqualTo("about to pause");
            assertThat(author.writer().setCampaignStatus(campaign.getId(), CampaignStatus.PAUSED)).isTrue();
            long pausedAt = System.currentTimeMillis();
            assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id=?", String.class, campaign.getId()))
                    .isEqualTo("PAUSED");
            assertThat(author.configs().eventCandidates("ADD_CART")).isEmpty();
            peer.engine().evaluate(event("still-cached"));
            assertThat(deliveries("still-cached")).isEqualTo(1);
            long observedStaleAt = System.currentTimeMillis();
            await().atMost(Duration.ofSeconds(4))
                    .until(() -> peer.configs().eventCandidates("ADD_CART").isEmpty());
            System.out.printf("Missed broadcast kept the pause stale at %d ms and cleared it by %d ms%n",
                    observedStaleAt - pausedAt, System.currentTimeMillis() - pausedAt);
            peer.engine().evaluate(event("after-ttl"));
            assertThat(deliveries("after-ttl")).isZero();
            assertThat(bucket().isExists()).isFalse();
        }
    }

    @Test
    void failedL2DeletionKeepsTheCommitAndExpiresThroughRedisTtl() throws Exception {
        denyCommands("no-cache-delete", "-del", "-unlink", "-eval", "-evalsha");
        try (var app = instance(Mode.MULTI_LEVEL, "5s", "2s", "no-cache-delete", null)) {
            var campaign = save(app.writer(), campaign("before edit"));
            assertThat(template(app)).isEqualTo("before edit");
            campaign.setMessageTemplate("after edit");
            assertThat(app.writer().updateCampaign(campaign)).isTrue();
            assertThat(bucket().isExists()).isTrue();
            assertThat(jdbc.queryForObject("SELECT message_template FROM campaign WHERE id=?",
                    String.class, campaign.getId())).isEqualTo("after edit");
            assertThat(template(app)).isEqualTo("before edit");
            assertThat(app.redisReads("hit")).isEqualTo(1);
            await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> assertThat(template(app)).isEqualTo("after edit"));
        }
    }

    @Test
    void cachedCampaignStillChecksItsNaturalEndTime() {
        try (var app = instance(Mode.MULTI_LEVEL)) {
            var campaign = campaign("ends soon");
            campaign.setEndTime(LocalDateTime.now().plusSeconds(3).withNano(0));
            save(app.writer(), campaign);
            app.engine().evaluate(event("before-natural-end"));
            assertThat(deliveries("before-natural-end")).isEqualTo(1);
            double queries = app.queries("join");
            await().atMost(Duration.ofSeconds(5)).until(() -> LocalDateTime.now().isAfter(campaign.getEndTime()));
            app.engine().evaluate(event("after-natural-end"));
            assertThat(deliveries("after-natural-end")).isZero();
            assertThat(app.queries("join")).isEqualTo(queries);
            assertThat(app.configs().eventCandidates("ADD_CART")).hasSize(1);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"CAFFEINE", "MULTI_LEVEL"})
    void caffeineCoalescesConcurrentColdReadsAndIsolatesCachedEntities(Mode mode) throws Exception {
        var hold = new HeldJoin();
        var pool = Executors.newFixedThreadPool(6);
        try (var app = instance(mode, "10s", "10s", null, hold)) {
            var campaign = campaign("isolated");
            app.writer().createCampaign(campaign, List.of(eventRule("original rule", "source", "web", 1, 1)));
            var reads = new ArrayList<Future<String>>();
            var started = new CountDownLatch(6);
            for (int i = 0; i < 6; i++) {
                reads.add(pool.submit(() -> {
                    started.countDown();
                    return template(app);
                }));
            }
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                hold.awaitResult();
                assertThat(app.queries("join")).isEqualTo(1);
            } finally {
                hold.release.countDown();
            }
            for (var read : reads) assertThat(read.get(5, TimeUnit.SECONDS)).isEqualTo("isolated");
            assertThat(app.queries("join")).isEqualTo(1);
            var config = app.configs().eventCandidates("ADD_CART").get(0);
            config.campaign().setMessageTemplate("modified by caller");
            config.rules().get(0).setRuleName("modified by caller");
            assertThat(template(app)).isEqualTo("isolated");
            assertThat(rules(app)).extracting(CampaignRule::getRuleName).containsExactly("original rule");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rejectsAnOuterReadViewAndLoadsTheLatestCommitOutsideIt() {
        var pool = Executors.newSingleThreadExecutor();
        try (var reader = instance(Mode.REDIS); var author = instance(Mode.REDIS)) {
            var campaign = save(author.writer(), campaign("original"));
            var tx = reader.transaction();
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            tx.executeWithoutResult(status -> {
                assertThat(statusOf(campaign)).isEqualTo("ACTIVE");
                var committed = pool.submit(() -> author.writer().setCampaignStatus(campaign.getId(), CampaignStatus.PAUSED));
                await().atMost(Duration.ofSeconds(5)).until(committed::isDone);
                assertThat(statusOf(campaign)).isEqualTo("ACTIVE");
                assertThatThrownBy(() -> reader.configs().eventCandidates("ADD_CART"))
                        .isInstanceOf(IllegalTransactionStateException.class);
                assertThatThrownBy(() -> reader.engine().evaluate(event("ambient-transaction")))
                        .isInstanceOf(IllegalTransactionStateException.class);
                assertThat(reader.queries("join")).isZero();
                assertThat(bucket().isExists()).isFalse();
            });
            assertThat(reader.configs().eventCandidates("ADD_CART")).isEmpty();
            assertThat(reader.queries("join")).isEqualTo(1);
            assertThat(author.configs().eventCandidates("ADD_CART")).isEmpty();
            assertThat(author.redisReads("hit")).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentOldReadUsesOnlyItsOriginalLifetime(boolean holdPastDeadline) throws Exception {
        var hold = new HeldJoin();
        var pool = Executors.newSingleThreadExecutor();
        long ttl = holdPastDeadline ? 800 : 2500;
        try (var reader = instance(Mode.REDIS, "5s", ttl + "ms", null, hold);
             var author = instance(Mode.REDIS, "5s", ttl + "ms", null, null)) {
            var campaign = save(author.writer(), campaign("old"));
            long startedAt = System.currentTimeMillis();
            var oldRead = pool.submit(() -> template(reader));
            long readAt;
            long pausedAt;
            try {
                hold.awaitResult();
                readAt = System.currentTimeMillis();
                assertThat(author.writer().setCampaignStatus(campaign.getId(), CampaignStatus.PAUSED)).isTrue();
                pausedAt = System.currentTimeMillis();
                long releaseAt = readAt + (holdPastDeadline ? ttl + 50 : 750);
                await().pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(4))
                        .until(() -> System.currentTimeMillis() >= releaseAt);
            } finally {
                hold.release.countDown();
            }
            assertThat(oldRead.get(5, TimeUnit.SECONDS)).isEqualTo("old");
            if (holdPastDeadline) {
                assertThat(bucket().isExists()).isFalse();
                assertThat(author.configs().eventCandidates("ADD_CART")).isEmpty();
            } else {
                assertThat(bucket().remainTimeToLive()).isBetween(1L, ttl - 600);
                assertThat(template(author)).isEqualTo("old");
                long observedStaleAt = System.currentTimeMillis();
                await().pollInterval(Duration.ofMillis(40)).atMost(Duration.ofMillis(ttl))
                        .until(() -> author.configs().eventCandidates("ADD_CART").isEmpty());
                long observedFreshAt = System.currentTimeMillis();
                assertThat(observedFreshAt).isLessThanOrEqualTo(readAt + ttl + 500);
                System.out.printf("Concurrent pause kept the old value at %d ms and read the new value by %d ms (read age %d ms)%n",
                        observedStaleAt - pausedAt, observedFreshAt - pausedAt, observedFreshAt - startedAt);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void redisReadOrFillFailureStillReturnsMysqlData(boolean denyGet) throws Exception {
        denyCommands("cache-io-error", denyGet ? "-get" : "+get", "-set", "-psetex", "-setex");
        try (var app = instance(Mode.REDIS, "5s", "10s", "cache-io-error", null)) {
            save(app.writer(), campaign("database result"));
            assertThat(template(app)).isEqualTo("database result");
            assertThat(app.queries("join")).isEqualTo(1);
            assertThat(app.redisReads(denyGet ? "error" : "miss")).isEqualTo(1);
            assertThat(bucket().isExists()).isFalse();
            assertThat(template(app)).isEqualTo("database result");
            assertThat(app.queries("join")).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void mysqlErrorPropagatesWithoutCachingAnEmptyResult(Mode mode) {
        try (var app = instance(mode)) {
            save(app.writer(), campaign("valid"));
            jdbc.execute("RENAME TABLE campaign_rule TO campaign_rule_offline");
            try {
                assertThatThrownBy(() -> app.engine().evaluate(event("db-error"))).isInstanceOf(BadSqlGrammarException.class);
                assertThat(bucket().isExists()).isFalse();
                assertThat(deliveries("db-error")).isZero();
            } finally {
                jdbc.execute("RENAME TABLE campaign_rule_offline TO campaign_rule");
            }
            app.engine().evaluate(event("db-error"));
            assertThat(deliveries("db-error")).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void delayedFailureRollsBackAllEventWritesBeforePublishing(Mode mode) {
        try (var app = instance(mode)) {
            save(app.writer(), campaign("first"));
            save(app.writer(), campaign("second"));
            seedDelayed(app);
            var redisQueue = redis.getBucket(QUEUE);
            redisQueue.set("wrong-type");
            var event = event("rollback-and-retry");
            try {
                assertThatThrownBy(() -> app.engine().evaluate(event))
                        .isInstanceOf(RedisException.class).hasMessageContaining("WRONGTYPE");
                assertThat(deliveries("rollback-and-retry")).isZero();
                verifyNoInteractions(app.context().getBean(DeliveryTaskPublisher.class));
            } finally {
                redisQueue.delete();
            }
            app.engine().evaluate(event);
            app.engine().evaluate(event);
            assertThat(deliveries("rollback-and-retry")).isEqualTo(2);
            assertThat(redis.getScoredSortedSet(QUEUE).size()).isEqualTo(1);
        }
    }

    static Stream<Arguments> poolCases() {
        return IntStream.of(4, 20, 32).boxed()
                .flatMap(threads -> Stream.of(Mode.values()).map(mode -> Arguments.of(mode, threads)));
    }

    @ParameterizedTest
    @MethodSource("poolCases")
    void fullDecisionsUseOneConnectionAtATimeOnColdAndWarmReads(Mode mode, int threads) throws Exception {
        try (var pool = new DecisionPool(); var app = instance(mode, "20s", "30s", null, null, pool)) {
            save(app.writer(), campaign("event for pool test"));
            seedDelayed(app);
            runDecisions(app, pool, threads, "cold");
            double joins = app.queries("join");
            double campaignQueries = app.queries("campaigns");
            if (mode.usesLocalCache()) {
                assertThat(joins).isEqualTo(1);
                assertThat(campaignQueries).isEqualTo(1);
            }
            pool.expectWarmReads = mode.usesLocalCache() || mode.usesRedisValues();
            if (threads > pool.getMaximumPoolSize()) pool.gate = new PoolGate(pool.getMaximumPoolSize());
            runDecisions(app, pool, threads, "warm");
            if (pool.expectWarmReads) {
                assertThat(app.queries("join")).isEqualTo(joins);
                assertThat(app.queries("campaigns")).isEqualTo(campaignQueries);
            }

            int expected = 2 * (threads - 1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM delivery_task", Integer.class)).isEqualTo(expected);
            assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT dedup_key) FROM delivery_task "
                    + "WHERE dispatch_status='PUBLISHED'", Integer.class)).isEqualTo(expected);
            assertThat(redis.getScoredSortedSet(QUEUE).size()).isEqualTo(expected);
            assertThat(pool.nestedBorrows.get()).isZero();
            assertThat(pool.timeouts.get()).isZero();
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()).isZero();
            System.out.printf("Decision pool %s with %d threads returned all connections (peak %d, %d tasks)%n",
                    mode, threads, pool.peakActive.get(), expected);
        }
    }

    private static void seedDelayed(Instance app) {
        var delayed = campaign("delayed");
        delayed.setTriggerType(TriggerType.DELAYED.name());
        delayed.setDelaySeconds(1800);
        save(app.writer(), delayed);
    }

    private static void runDecisions(Instance app, DecisionPool pool, int threads, String prefix) throws Exception {
        var executor = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(threads);
        var tasks = new ArrayList<Future<?>>();
        var gate = pool.gate;
        try {
            for (int i = 0; i < threads; i++) {
                // One pair shares the same event to exercise the real SQL and Redis deduplication.
                var event = event(prefix + "-" + Math.min(i, threads - 2));
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Decision start barrier timed out");
                    app.engine().evaluate(event);
                    return null;
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            if (gate != null) {
                // Stop at the first insert with each transaction's connection already checked out.
                assertThat(gate.occupied.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(pool.getMaximumPoolSize());
                await().pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(2))
                        .until(() -> pool.getHikariPoolMXBean().getThreadsAwaitingConnection() > 0);
                gate.release.countDown();
            }
            for (Future<?> task : tasks) task.get(30, TimeUnit.SECONDS);
        } finally {
            if (gate != null) gate.release.countDown();
            executor.shutdownNow();
        }
    }

    private static Campaign campaign(String name) {
        return Campaign.builder().name(name).triggerType("EVENT").eventTypes("ADD_CART").status("ACTIVE")
                .channel("IN_APP").messageTemplate(name).build();
    }

    private static Campaign save(CampaignConfigWriter writer, Campaign campaign) {
        writer.createCampaign(campaign, List.of());
        return campaign;
    }

    private static CampaignRule eventRule(String name, String key, String value, int priority, int enabled) {
        return CampaignRule.builder().ruleName(name).ruleType("EVENT").priority(priority).enabled(enabled)
                .ruleConfig(JsonUtil.toJson(Map.of("propertyKey", key, "propertyValue", value))).build();
    }

    private static String ruleJson(Long id) {
        return jdbc.queryForObject("SELECT rule_config FROM campaign_rule WHERE id=?", String.class, id);
    }

    private static String statusOf(Campaign campaign) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id=?", String.class, campaign.getId());
    }

    private static Map<String, Object> event(String id) {
        return Map.of("eventId", id, "eventType", "ADD_CART", "userId", USER, "effectiveEventTime", EVENT_TIME.toString(),
                "properties", Map.of("cartItemId", "sku-1", "source", "web", "category", "books"));
    }

    private static long deliveries(String eventId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM delivery_task WHERE trigger_event_id=?", Long.class, eventId);
    }

    private static List<CampaignRule> rules(Instance app) {
        return app.configs().eventCandidates("ADD_CART").get(0).rules();
    }

    private static String template(Instance app) {
        return app.configs().eventCandidates("ADD_CART").get(0).campaign().getMessageTemplate();
    }

    private static RBucket<String> bucket() {
        return redis.getBucket(CONFIG_KEY, StringCodec.INSTANCE);
    }

    private static RedissonClient newRedis(String username) {
        var config = new Config();
        var server = config.useSingleServer().setAddress("redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379))
                .setConnectionMinimumIdleSize(1).setSubscriptionConnectionMinimumIdleSize(1).setRetryAttempts(0);
        if (username != null) server.setUsername(username).setPassword("campaign-test");
        return Redisson.create(config);
    }

    private static void denyCommands(String username, String... aclRules) throws Exception {
        var args = new ArrayList<>(List.of("redis-cli", "ACL", "SETUSER", username, "reset", "on",
                ">campaign-test", "~*", "&*", "+@all"));
        args.addAll(List.of(aclRules));
        var result = REDIS.execInContainer(args.toArray(String[]::new));
        assertThat(result.getStdout()).contains("OK");
    }

    private static Instance instance(Mode mode) {
        return instance(mode, "20s", "30s", null, null);
    }

    private static Instance instance(Mode mode, String localTtl, String redisTtl, String username, HeldJoin hold) {
        return instance(mode, localTtl, redisTtl, username, hold, null);
    }

    private static Instance instance(Mode mode, String localTtl, String redisTtl, String username, HeldJoin hold,
                                     DecisionPool pool) {
        var context = new AnnotationConfigApplicationContext();
        TestPropertyValues.of("pulseflow.campaign.config-mode=" + mode, "pulseflow.campaign.local-ttl=" + localTtl,
                "pulseflow.campaign.redis-ttl=" + redisTtl).applyTo(context);
        DataSource instanceDataSource = pool == null ? dataSource : pool;
        context.registerBean(DataSource.class, () -> instanceDataSource, bean -> bean.setDestroyMethodName(""));
        context.registerBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(instanceDataSource));
        context.registerBean(RedissonClient.class, () -> newRedis(username), bean -> bean.setDestroyMethodName("shutdown"));
        context.registerBean(SimpleMeterRegistry.class);
        if (hold != null) context.registerBean(Interceptor.class, () -> hold);
        if (pool == null) {
            context.registerBean(DeliveryTaskPublisher.class, () -> mock(DeliveryTaskPublisher.class));
        } else {
            context.register(DecisionKafkaConfig.class);
            context.registerBean(DeliveryTaskPublisher.class);
            context.registerBean(PoolSqlProbe.class, () -> new PoolSqlProbe(mode, pool));
            context.registerBean(BeanPostProcessor.class, () -> observeCandidateReads(mode, pool));
        }
        context.register(InstanceConfig.class);
        context.refresh();
        return new Instance(context);
    }

    private static BeanPostProcessor observeCandidateReads(Mode mode, DecisionPool pool) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!(bean instanceof CampaignConfigService configs)) return bean;
                var observed = spy(configs);
                doAnswer(call -> checkConfigRead(mode, pool, () -> configs.eventCandidates(call.getArgument(0))))
                        .when(observed).eventCandidates(anyString());
                doAnswer(call -> checkConfigRead(mode, pool, () -> configs.delayedCandidates(call.getArgument(0))))
                        .when(observed).delayedCandidates(anyString());
                return observed;
            }
        };
    }

    private static List<CampaignConfig> checkConfigRead(Mode mode, DecisionPool pool,
                                                        Supplier<List<CampaignConfig>> read) {
        boolean original = mode == Mode.ORIGINAL;
        var loans = pool.threadLoans.get();
        int priorBorrows = loans.total;
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isEqualTo(original);
        assertThat(loans.active).isEqualTo(original ? 1 : 0);
        var result = read.get();
        assertThat(loans.active).isEqualTo(original ? 1 : 0);
        if (pool.expectWarmReads) assertThat(loans.total).isEqualTo(priorBorrows);
        return result;
    }

    @Configuration(proxyBeanMethods = false)
    static class DecisionKafkaConfig {
        @Bean
        DefaultKafkaProducerFactory<String, String> decisionProducers() {
            return new DefaultKafkaProducerFactory<>(Map.of(
                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        }

        @Bean
        KafkaTemplate<String, String> decisionKafka(DefaultKafkaProducerFactory<String, String> decisionProducers) {
            return new KafkaTemplate<>(decisionProducers);
        }
    }

    @Intercepts({
            @Signature(type = Executor.class, method = "query",
                    args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
            @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class})
    })
    private record PoolSqlProbe(Mode mode, DecisionPool pool) implements Interceptor {
        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            var statement = (MappedStatement) invocation.getArgs()[0];
            if (statement.getSqlCommandType() == SqlCommandType.SELECT
                    && statement.getId().startsWith(CampaignMapper.class.getName() + ".")) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isEqualTo(mode == Mode.ORIGINAL);
            } else if (statement.getId().equals(DeliveryTaskMapper.class.getName() + ".insert")) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                var gate = pool.gate;
                if (gate != null) gate.waitForCapacity();
            }
            return invocation.proceed();
        }
    }

    private static class PoolGate {
        private final CountDownLatch occupied;
        private final CountDownLatch release = new CountDownLatch(1);

        PoolGate(int capacity) {
            occupied = new CountDownLatch(capacity);
        }

        void waitForCapacity() throws InterruptedException {
            occupied.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Pool saturation probe timed out");
        }
    }

    /** Track loans per thread to detect nesting even in a wave that does not saturate Hikari. */
    private static class DecisionPool extends HikariDataSource {
        private final ThreadLocal<Loans> threadLoans = ThreadLocal.withInitial(Loans::new);
        private final AtomicInteger nestedBorrows = new AtomicInteger();
        private final AtomicInteger timeouts = new AtomicInteger();
        private final AtomicInteger peakActive = new AtomicInteger();
        private volatile boolean expectWarmReads;
        private volatile PoolGate gate;

        DecisionPool() {
            super(poolConfig());
        }

        @Override
        public Connection getConnection() throws SQLException {
            var loans = threadLoans.get();
            if (loans.active > 0) nestedBorrows.incrementAndGet();
            Connection delegate;
            try {
                delegate = super.getConnection();
            } catch (SQLTransientConnectionException failure) {
                timeouts.incrementAndGet();
                throw failure;
            }
            loans.active++;
            loans.total++;
            peakActive.accumulateAndGet(getHikariPoolMXBean().getActiveConnections(), Math::max);
            var closed = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        try {
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        } finally {
                            if (method.getName().equals("close") && closed.compareAndSet(false, true)) loans.active--;
                        }
                    });
        }

        private static HikariConfig poolConfig() {
            var config = new HikariConfig();
            config.setJdbcUrl(MYSQL.getJdbcUrl());
            config.setUsername(MYSQL.getUsername());
            config.setPassword(MYSQL.getPassword());
            config.setMaximumPoolSize(20);
            config.setMinimumIdle(1);
            config.setConnectionTimeout(4000);
            return config;
        }

        private static class Loans {
            int active;
            int total;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @MapperScan(basePackageClasses = CampaignMapper.class, annotationClass = Mapper.class)
    @Import({MybatisPlusAutoConfiguration.class, MyMetaObjectHandler.class, CampaignConfigQueries.class,
            CampaignConfigService.class, CampaignConfigCache.class, CampaignConfigMetrics.class, CampaignConfigWriter.class,
            DecisionEngine.class, ProfileService.class, UserPreferenceService.class, DeliveryService.class, DelayedTaskManager.class})
    static class InstanceConfig {}

    private record Instance(AnnotationConfigApplicationContext context) implements AutoCloseable {
        CampaignConfigService configs() {
            return context.getBean(CampaignConfigService.class);
        }

        CampaignConfigWriter writer() {
            return context.getBean(CampaignConfigWriter.class);
        }

        DecisionEngine engine() {
            return context.getBean(DecisionEngine.class);
        }

        double queries(String statement) {
            return meters().get("pulseflow.campaign.config.mysql.queries").tag("statement", statement).counter().count();
        }

        double localHits() {
            return meters().get("cache.gets").tags("cache", "campaign.config", "result", "hit").functionCounter().count();
        }

        double redisReads(String result) {
            return meters().get("pulseflow.campaign.config.redis.reads").tag("result", result).counter().count();
        }

        TransactionTemplate transaction() {
            return new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        }

        private SimpleMeterRegistry meters() {
            return context.getBean(SimpleMeterRegistry.class);
        }

        @Override
        public void close() {
            context.close();
        }
    }

    /** Lets a real SELECT complete before another transaction commits a change. */
    @Intercepts(@Signature(type = Executor.class, method = "query",
            args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}))
    private static class HeldJoin implements Interceptor {
        private final AtomicBoolean firstJoin = new AtomicBoolean(true);
        private final CountDownLatch selected = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            Object result = invocation.proceed();
            var statement = (MappedStatement) invocation.getArgs()[0];
            if (statement.getId().endsWith(".selectEventConfigs") && firstJoin.compareAndSet(true, false)) {
                selected.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release JOIN");
            }
            return result;
        }

        void awaitResult() throws InterruptedException {
            assertThat(selected.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
