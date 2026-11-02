package com.back.catchmate.notification.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.back.catchmate.global.config.data.JpaAuditingConfig;
import com.back.catchmate.global.config.data.QuerydslConfig;
import com.back.catchmate.notification.domain.NotificationOutbox;
import com.back.catchmate.notification.domain.NotificationOutboxRepository;
import com.back.catchmate.notification.infrastructure.NotificationOutboxRepositoryImpl;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// 선점 격리 수준을 REPEATABLE READ(수정 전)와 READ COMMITTED(현재 코드)로 나눠 같은 부하에서 데드락 수를 잰다.
// 운영보다 훨씬 몰린 스트레스 조건이라 절대 빈도가 아니라 격리 수준 간 차이만 본다. ./gradlew benchTest 로만 돈다.
@Tag("bench")
@DataJpaTest(
        properties = {
            "spring.jpa.hibernate.ddl-auto=create-drop",
            "spring.datasource.hikari.maximum-pool-size=30",
            "logging.level.org.hibernate.engine.jdbc.spi.SqlExceptionHelper=OFF"
        })
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ImportAutoConfiguration(JdbcTemplateAutoConfiguration.class)
@Import({
    QuerydslConfig.class,
    JpaAuditingConfig.class,
    NotificationOutboxRepositoryImpl.class,
    OutboxStateTransitioner.class,
    OutboxClaimDeadlockBenchTest.MeterConfig.class
})
@Testcontainers(disabledWithoutDocker = true)
class OutboxClaimDeadlockBenchTest {

    private static final Logger log = LoggerFactory.getLogger(OutboxClaimDeadlockBenchTest.class);

    private static final int MAX_RETRY_COUNT = 5;
    private static final int BATCH_SIZE = 500;
    private static final int ROUNDS = 3;
    private static final long RUN_MILLIS = 15_000;
    private static final long SCHEDULER_INTERVAL_MILLIS = 200;

    // innodb_metrics 를 읽으려면 root 권한이 필요하다.
    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0").withUsername("root");

    @TestConfiguration
    static class MeterConfig {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    private record Scenario(String name, int threads, int rooms, int roomSize, boolean scheduler) {}

    private record Result(long inserted, long claimed, long duplicated, long deadlocks) {}

    @Autowired
    private OutboxStateTransitioner outboxStateTransitioner;

    @Autowired
    private NotificationOutboxRepository notificationOutboxRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void compareIsolationLevels() throws Exception {
        List<Scenario> scenarios = List.of(
                new Scenario("16스레드·방20개(4인)·스케줄러 포함", 16, 20, 4, true),
                new Scenario("8스레드·방20개(8인)", 8, 20, 8, false),
                new Scenario("4스레드·방200개(4인)", 4, 200, 4, false));
        for (Scenario scenario : scenarios) {
            for (int round = 1; round <= ROUNDS; round++) {
                Result before = run(scenario, false);
                Result after = run(scenario, true);
                log.info(
                        "BENCH 선점 scenario={}, round={}, RR 데드락={}, RC 데드락={}, RR 선점={}, RC 선점={}, RR 중복={}, RC 중복={}, RR 적재={}, RC 적재={}",
                        scenario.name(),
                        round,
                        before.deadlocks(),
                        after.deadlocks(),
                        before.claimed(),
                        after.claimed(),
                        before.duplicated(),
                        after.duplicated(),
                        before.inserted(),
                        after.inserted());
                assertThat(before.duplicated() + after.duplicated()).isZero();
                assertThat(before.claimed()).isEqualTo(before.inserted());
                assertThat(after.claimed()).isEqualTo(after.inserted());
            }
        }
    }

    private Result run(Scenario scenario, boolean readCommitted) throws Exception {
        jdbcTemplate.update("DELETE FROM notification_outbox");
        long deadlocksBefore = deadlockCount();
        AtomicLong inserted = new AtomicLong();
        Set<Long> claimedIds = ConcurrentHashMap.newKeySet();
        AtomicLong duplicated = new AtomicLong();
        long stopAt = System.currentTimeMillis() + RUN_MILLIS;

        int threadCount = scenario.threads() + (scenario.scheduler() ? 1 : 0);
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        try {
            List<Future<?>> workers = new ArrayList<>();
            for (int thread = 0; thread < scenario.threads(); thread++) {
                long seed = thread;
                workers.add(executor.submit(() -> {
                    Random random = new Random(seed);
                    while (System.currentTimeMillis() < stopAt) {
                        List<Long> recipients = pickRecipients(scenario, random);
                        notificationOutboxRepository.saveAllInBatch(recipients.stream()
                                .map(recipient -> NotificationOutbox.create(recipient, "t", "t", "b", "{}"))
                                .toList());
                        inserted.addAndGet(recipients.size());
                        claimAndComplete(
                                () -> outboxClaimByRecipients(recipients, readCommitted), claimedIds, duplicated);
                    }
                }));
            }
            if (scenario.scheduler()) {
                workers.add(executor.submit(() -> {
                    while (System.currentTimeMillis() < stopAt) {
                        claimAndComplete(() -> outboxClaimAll(readCommitted), claimedIds, duplicated);
                        sleepQuietly(SCHEDULER_INTERVAL_MILLIS);
                    }
                }));
            }
            for (Future<?> worker : workers) {
                worker.get();
            }
        } finally {
            executor.shutdownNow();
        }
        // 데드락으로 물러난 행은 PENDING 으로 남아 다음 주기 스케줄러가 가져간다. 유실이 없는지 끝까지 비운다.
        long deadlocks = deadlockCount() - deadlocksBefore;
        int drained;
        do {
            drained = claimAndComplete(() -> outboxClaimAll(true), claimedIds, duplicated);
        } while (drained > 0);
        return new Result(inserted.get(), claimedIds.size(), duplicated.get(), deadlocks);
    }

    private int claimAndComplete(
            Supplier<List<NotificationOutbox>> claim, Set<Long> claimedIds, AtomicLong duplicated) {
        List<NotificationOutbox> claimed;
        try {
            claimed = claim.get();
        } catch (ConcurrencyFailureException e) {
            return 0;
        }
        for (NotificationOutbox outbox : claimed) {
            if (!claimedIds.add(outbox.getId())) {
                duplicated.incrementAndGet();
            }
        }
        outboxStateTransitioner.applyDispatchResults(claimed, List.of(), List.of(), Map.of(), MAX_RETRY_COUNT);
        return claimed.size();
    }

    private List<NotificationOutbox> outboxClaimByRecipients(List<Long> recipients, boolean readCommitted) {
        if (readCommitted) {
            return outboxStateTransitioner.claimPendingByRecipientIds(recipients, BATCH_SIZE);
        }
        return inRepeatableRead(
                () -> claim(notificationOutboxRepository.findPendingByRecipientIdsForUpdate(recipients, BATCH_SIZE)));
    }

    private List<NotificationOutbox> outboxClaimAll(boolean readCommitted) {
        if (readCommitted) {
            return outboxStateTransitioner.claimPendingNotifications(MAX_RETRY_COUNT, BATCH_SIZE);
        }
        return inRepeatableRead(
                () -> claim(notificationOutboxRepository.findPendingForUpdate(MAX_RETRY_COUNT, BATCH_SIZE)));
    }

    private List<NotificationOutbox> claim(List<NotificationOutbox> pending) {
        pending.forEach(NotificationOutbox::startProcessing);
        notificationOutboxRepository.updateAll(pending);
        return pending;
    }

    // 수정 전 트랜잭션 속성을 재현한다. 본문은 OutboxStateTransitioner 의 선점 메서드와 같다.
    private List<NotificationOutbox> inRepeatableRead(Supplier<List<NotificationOutbox>> body) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return transaction.execute(status -> body.get());
    }

    private static List<Long> pickRecipients(Scenario scenario, Random random) {
        long room = random.nextInt(scenario.rooms());
        int sender = random.nextInt(scenario.roomSize());
        List<Long> recipients = new ArrayList<>();
        for (int member = 0; member < scenario.roomSize(); member++) {
            if (member != sender) {
                recipients.add(room * 1_000 + member);
            }
        }
        return recipients;
    }

    private long deadlockCount() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count FROM information_schema.innodb_metrics WHERE name = 'lock_deadlocks'", Long.class);
        return count != null ? count : 0L;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
