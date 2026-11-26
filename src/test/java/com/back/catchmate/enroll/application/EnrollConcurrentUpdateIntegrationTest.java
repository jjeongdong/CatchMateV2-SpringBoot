package com.back.catchmate.enroll.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;

import com.back.catchmate.board.application.BoardCommandService;
import com.back.catchmate.board.application.BoardQueryApi;
import com.back.catchmate.board.application.event.BoardEnrollSeatClaimedListener;
import com.back.catchmate.board.domain.Board;
import com.back.catchmate.board.infrastructure.BoardJpaRepository;
import com.back.catchmate.board.infrastructure.BoardRepositoryImpl;
import com.back.catchmate.enroll.domain.AcceptStatus;
import com.back.catchmate.enroll.domain.Enroll;
import com.back.catchmate.enroll.domain.EnrollAcceptIdempotencyStore;
import com.back.catchmate.enroll.domain.EnrollRepository;
import com.back.catchmate.enroll.infrastructure.EnrollJpaRepository;
import com.back.catchmate.enroll.infrastructure.EnrollRepositoryImpl;
import com.back.catchmate.game.application.GameQueryApi;
import com.back.catchmate.global.config.data.JpaAuditingConfig;
import com.back.catchmate.global.config.data.QuerydslConfig;
import com.back.catchmate.global.config.web.RetryConfig;
import com.back.catchmate.user.application.UserQueryApi;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// 타이밍에 기대면 재현이 들쭉날쭉하므로, 첫 트랜잭션이 신청을 읽은 직후 상대 요청을 끝까지 실행해 순서를 고정한다.
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
    QuerydslConfig.class,
    JpaAuditingConfig.class,
    RetryConfig.class,
    EnrollCommandService.class,
    EnrollAcceptExecutor.class,
    EnrollRepositoryImpl.class,
    BoardCommandService.class,
    BoardRepositoryImpl.class,
    BoardEnrollSeatClaimedListener.class
})
@Testcontainers(disabledWithoutDocker = true)
class EnrollConcurrentUpdateIntegrationTest {

    private static final Long WRITER_ID = 9L;
    private static final Long APPLICANT_ID = 1L;
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @MockitoBean
    private EnrollFirstComeExecutor enrollFirstComeExecutor;

    @MockitoBean
    private GameQueryApi gameQueryApi;

    @MockitoBean
    private UserQueryApi userQueryApi;

    @MockitoBean
    private BoardQueryApi boardQueryApi;

    @MockitoBean
    private EnrollAcceptIdempotencyStore idempotencyStore;

    @MockitoSpyBean
    private EnrollRepository enrollRepository;

    @Autowired
    private EnrollCommandService enrollCommandService;

    @Autowired
    private BoardJpaRepository boardJpaRepository;

    @Autowired
    private EnrollJpaRepository enrollJpaRepository;

    private Long boardId;
    private Long enrollId;

    @BeforeEach
    void setUp() {
        given(idempotencyStore.acquire(anyLong())).willReturn(true);
        Board board = boardJpaRepository.save(
                Board.create(WRITER_ID, "t", "c", 4, null, null, false, null, null, false, NOW));
        boardId = board.getId();
        enrollId = enrollJpaRepository
                .save(Enroll.create(APPLICANT_ID, boardId, WRITER_ID, "a"))
                .getId();
    }

    @Test
    @DisplayName("읽음 처리 중 수락이 먼저 커밋되어도 수락이 사라지지 않고 읽음도 반영된다")
    void markAsReadKeepsConcurrentAccept() {
        // given
        runAfterFirstRead(() -> enrollCommandService.acceptEnroll(WRITER_ID, enrollId));

        // when
        enrollCommandService.markEnrollAsRead(WRITER_ID, enrollId);

        // then
        Enroll enroll = enrollJpaRepository.findById(enrollId).orElseThrow();
        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.ACCEPTED);
        assertThat(enroll.isNewEnroll()).isFalse();
        assertThat(currentPerson()).isEqualTo(2);
    }

    @Test
    @DisplayName("수락 중 읽음 처리가 먼저 커밋되면 수락을 재시도해 둘 다 반영된다")
    void acceptRetriesAfterConcurrentMarkAsRead() {
        // given
        runAfterFirstRead(() -> enrollCommandService.markEnrollAsRead(WRITER_ID, enrollId));

        // when
        enrollCommandService.acceptEnroll(WRITER_ID, enrollId);

        // then
        Enroll enroll = enrollJpaRepository.findById(enrollId).orElseThrow();
        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.ACCEPTED);
        assertThat(enroll.isNewEnroll()).isFalse();
        assertThat(currentPerson()).isEqualTo(2);
    }

    @Test
    @DisplayName("거절 중 수락이 먼저 커밋되면 거절은 충돌로 실패하고 수락이 유지된다")
    void rejectFailsAfterConcurrentAccept() {
        // given
        runAfterFirstRead(() -> enrollCommandService.acceptEnroll(WRITER_ID, enrollId));

        // when & then
        assertThatThrownBy(() -> enrollCommandService.rejectEnroll(WRITER_ID, enrollId))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(enrollJpaRepository.findById(enrollId).orElseThrow().getAcceptStatus())
                .isEqualTo(AcceptStatus.ACCEPTED);
        assertThat(currentPerson()).isEqualTo(2);
    }

    @Test
    @DisplayName("신청 취소 중 수락이 먼저 커밋되면 취소는 충돌로 실패하고 수락된 신청이 남는다")
    void cancelFailsAfterConcurrentAccept() {
        // given
        runAfterFirstRead(() -> enrollCommandService.acceptEnroll(WRITER_ID, enrollId));

        // when & then
        assertThatThrownBy(() -> enrollCommandService.deleteEnroll(APPLICANT_ID, enrollId))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(enrollJpaRepository.findById(enrollId)).isPresent();
    }

    private int currentPerson() {
        return boardJpaRepository.findById(boardId).orElseThrow().getCurrentPerson();
    }

    private void runAfterFirstRead(Runnable competitor) {
        AtomicBoolean fired = new AtomicBoolean();
        willAnswer(invocation -> {
                    Enroll loaded = (Enroll) invocation.callRealMethod();
                    if (fired.compareAndSet(false, true)) {
                        runInOtherThread(competitor);
                    }
                    return loaded;
                })
                .given(enrollRepository)
                .getById(enrollId);
    }

    // 상대 요청은 자기 트랜잭션으로 커밋까지 끝나야 하므로 스레드를 나눈다. 실패는 테스트 실패로 드러나게 다시 던진다.
    private static void runInOtherThread(Runnable competitor) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(competitor).get();
        } finally {
            executor.shutdownNow();
        }
    }
}
