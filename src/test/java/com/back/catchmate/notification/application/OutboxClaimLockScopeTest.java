package com.back.catchmate.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.willAnswer;

import com.back.catchmate.global.config.data.JpaAuditingConfig;
import com.back.catchmate.global.config.data.QuerydslConfig;
import com.back.catchmate.notification.domain.NotificationOutbox;
import com.back.catchmate.notification.domain.NotificationOutboxRepository;
import com.back.catchmate.notification.infrastructure.NotificationOutboxRepositoryImpl;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// 선점 데드락은 갭 락에서 시작한다. 선점 UPDATE 가 (recipient_id, status) 인덱스에 새 항목을 넣으려다 상대의 갭 락과
// 서로를 기다린다. 스트레스 결과는 들쭉날쭉하므로, 선점 직후 실제로 잡은 잠금을 읽어 원인이 없어졌는지 확인한다.
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ImportAutoConfiguration(JdbcTemplateAutoConfiguration.class)
@Import({
    QuerydslConfig.class,
    JpaAuditingConfig.class,
    NotificationOutboxRepositoryImpl.class,
    OutboxStateTransitioner.class,
    OutboxClaimLockScopeTest.MeterConfig.class
})
@Testcontainers(disabledWithoutDocker = true)
class OutboxClaimLockScopeTest {

    private static final int MAX_RETRY_COUNT = 5;
    private static final int BATCH_SIZE = 10;

    // performance_schema.data_locks 를 읽으려면 root 권한이 필요하다.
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

    @MockitoSpyBean
    private NotificationOutboxRepository notificationOutboxRepository;

    @Autowired
    private OutboxStateTransitioner outboxStateTransitioner;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<String> lockModes = new ArrayList<>();

    @BeforeEach
    void setUp() {
        insert(1L, "PENDING");
        insert(2L, "PENDING");
        insert(2L, "SUCCESS");
        insert(3L, "PENDING");
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM notification_outbox");
    }

    @Test
    @DisplayName("여러 수신자 선점은 갭 락을 잡지 않는다")
    void recipientsClaimTakesNoGapLock() {
        // given
        willAnswer(recordLocks())
                .given(notificationOutboxRepository)
                .findPendingByRecipientIdsForUpdate(any(), anyInt());

        // when
        List<NotificationOutbox> claimed =
                outboxStateTransitioner.claimPendingByRecipientIds(List.of(1L, 2L), BATCH_SIZE);

        // then
        assertThat(claimed).hasSize(2);
        assertThat(lockModes).isNotEmpty().allMatch("X,REC_NOT_GAP"::equals);
    }

    @Test
    @DisplayName("단건 수신자 선점은 갭 락을 잡지 않는다")
    void singleRecipientClaimTakesNoGapLock() {
        // given
        willAnswer(recordLocks()).given(notificationOutboxRepository).findPendingByRecipientIdForUpdate(anyLong());

        // when
        List<NotificationOutbox> claimed = outboxStateTransitioner.claimPendingByRecipientId(2L);

        // then
        assertThat(claimed).hasSize(1);
        assertThat(lockModes).isNotEmpty().allMatch("X,REC_NOT_GAP"::equals);
    }

    @Test
    @DisplayName("스케줄러 선점은 갭 락을 잡지 않는다")
    void schedulerClaimTakesNoGapLock() {
        // given
        willAnswer(recordLocks()).given(notificationOutboxRepository).findPendingForUpdate(anyInt(), anyInt());

        // when
        List<NotificationOutbox> claimed =
                outboxStateTransitioner.claimPendingNotifications(MAX_RETRY_COUNT, BATCH_SIZE);

        // then
        assertThat(claimed).hasSize(3);
        assertThat(lockModes).isNotEmpty().allMatch("X,REC_NOT_GAP"::equals);
    }

    @Test
    @DisplayName("정체 행 회수는 갭 락을 잡지 않는다")
    void stuckRecoveryTakesNoGapLock() {
        // given
        insert(4L, "PROCESSING");
        willAnswer(recordLocks()).given(notificationOutboxRepository).findStuckProcessingForUpdate(any(), anyInt());

        // when
        int recovered = outboxStateTransitioner.recoverStuckProcessing(
                LocalDateTime.of(2030, 1, 1, 0, 0), MAX_RETRY_COUNT, BATCH_SIZE);

        // then
        assertThat(recovered).isEqualTo(1);
        assertThat(lockModes).isNotEmpty().allMatch("X,REC_NOT_GAP"::equals);
    }

    // 선점 트랜잭션이 커밋하기 전, 조회가 끝난 시점의 잠금을 읽는다.
    private Answer<Object> recordLocks() {
        return invocation -> {
            Object result = invocation.callRealMethod();
            lockModes.addAll(jdbcTemplate.queryForList(
                    """
                    SELECT lock_mode FROM performance_schema.data_locks
                    WHERE object_name = 'notification_outbox' AND lock_type = 'RECORD'
                    """,
                    String.class));
            return result;
        };
    }

    private void insert(Long recipientId, String status) {
        jdbcTemplate.update(
                """
                INSERT INTO notification_outbox
                    (recipient_id, fcm_token, title, body, payload, retry_count, status, created_at, modified_at)
                VALUES (?, 't', 't', 'b', '{}', 0, ?, '2026-01-01', '2026-01-01')
                """,
                recipientId,
                status);
    }
}
