package com.back.catchmate.enroll.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.back.catchmate.CatchmateApplication;
import com.back.catchmate.board.application.BoardCommandService;
import com.back.catchmate.board.domain.Board;
import com.back.catchmate.board.domain.exception.BoardFullException;
import com.back.catchmate.board.domain.exception.BoardNotFoundException;
import com.back.catchmate.board.infrastructure.BoardJpaRepository;
import com.back.catchmate.chat.application.ChatCommandService;
import com.back.catchmate.chat.domain.ChatRoomMember;
import com.back.catchmate.chat.infrastructure.ChatRoomJpaRepository;
import com.back.catchmate.chat.infrastructure.ChatRoomMemberJpaRepository;
import com.back.catchmate.enroll.application.dto.command.EnrollCreateCommand;
import com.back.catchmate.enroll.domain.exception.EnrollAlreadyAcceptedException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeConflictException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeRejoinNotAllowedException;
import com.back.catchmate.enroll.infrastructure.EnrollJpaRepository;
import com.back.catchmate.global.error.BusinessException;
import com.back.catchmate.user.domain.User;
import com.back.catchmate.user.infrastructure.UserJpaRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// 설계 4장의 요구사항을 실제 채팅·알림 리스너까지 붙여 확인한다. 불변식은 설계 5장과 같다.
@SpringBootTest(classes = CatchmateApplication.class)
@ActiveProfiles("first-come-it")
@Testcontainers(disabledWithoutDocker = true)
class EnrollFirstComeConcurrencyIntegrationTest {

    private static final LocalDateTime OPEN_AT = LocalDateTime.of(2020, 1, 1, 12, 0);
    private static final EnrollCreateCommand COMMAND = new EnrollCreateCommand("a");

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7.2").withExposedPorts(6379);

    @Autowired
    private EnrollCommandService enrollCommandService;

    @Autowired
    private EnrollFirstComeExecutor enrollFirstComeExecutor;

    @Autowired
    private BoardCommandService boardCommandService;

    @Autowired
    private ChatCommandService chatCommandService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private BoardJpaRepository boardJpaRepository;

    @Autowired
    private EnrollJpaRepository enrollJpaRepository;

    @Autowired
    private UserJpaRepository userJpaRepository;

    @Autowired
    private ChatRoomJpaRepository chatRoomJpaRepository;

    @Autowired
    private ChatRoomMemberJpaRepository chatRoomMemberJpaRepository;

    private Long user() {
        long unique = System.nanoTime();
        return userJpaRepository
                .save(User.create(
                        "KAKAO",
                        "it-" + unique,
                        "it-" + unique + "@test.com",
                        "it-" + unique,
                        'M',
                        LocalDate.of(2000, 1, 1),
                        1L,
                        "https://example.com/profile.png",
                        null))
                .getId();
    }

    private List<Long> users(int count) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(user());
        }
        return ids;
    }

    // 작성자도 채팅 멤버로 넣어 "활성 멤버 수 = 현재 인원" 불변식을 그대로 검사한다.
    private Long firstComeBoard(Long writerId, int maxPerson) {
        Long boardId = boardJpaRepository
                .save(Board.createFirstCome(
                        writerId, "t", "c", maxPerson, 1L, 100L, true, null, null, true, OPEN_AT, OPEN_AT))
                .getId();
        chatCommandService.addBoardChatRoomMember(boardId, writerId);
        return boardId;
    }

    private int currentPerson(Long boardId) {
        return jdbcTemplate.queryForObject(
                "SELECT current_person FROM boards WHERE board_id = ?", Integer.class, boardId);
    }

    private int maxPerson(Long boardId) {
        return jdbcTemplate.queryForObject("SELECT max_person FROM boards WHERE board_id = ?", Integer.class, boardId);
    }

    // 취소한 참여는 행이 남으므로 자리를 차지한 신청만 센다.
    private long enrollCount(Long boardId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM enrolls WHERE board_id = ? AND accept_status <> 'CANCELLED'",
                Long.class,
                boardId);
    }

    private long notificationCount(Long boardId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE board_id = ?", Long.class, boardId);
    }

    private List<Long> activeMembers(Long boardId) {
        Long roomId = chatRoomJpaRepository.findByBoardId(boardId).orElseThrow().getId();
        return chatRoomMemberJpaRepository.findActiveByChatRoomId(roomId).stream()
                .map(ChatRoomMember::getUserId)
                .toList();
    }

    private void assertInvariants(Long boardId) {
        assertThat(currentPerson(boardId)).isLessThanOrEqualTo(maxPerson(boardId));
        assertThat((long) currentPerson(boardId)).isEqualTo(1 + enrollCount(boardId));
        assertThat(activeMembers(boardId)).hasSize(currentPerson(boardId));
    }

    private Callable<Boolean> confirm(Long userId, Long boardId) {
        return () -> {
            enrollCommandService.confirmFirstComeEnroll(userId, boardId, COMMAND);
            return true;
        };
    }

    private Callable<Boolean> cancel(Long userId, Long enrollId) {
        return () -> {
            enrollCommandService.cancelFirstComeEnroll(userId, enrollId);
            return true;
        };
    }

    // 예상한 거절(BusinessException)은 실패로 세고, 그 밖의 예외는 500 이 될 것이므로 모아 돌려준다.
    private Result runAll(List<Callable<Boolean>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        Queue<Throwable> unexpected = new ConcurrentLinkedQueue<>();
        AtomicInteger conflicts = new AtomicInteger();
        List<Future<Boolean>> futures = new ArrayList<>();
        for (Callable<Boolean> task : tasks) {
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    return task.call();
                } catch (EnrollFirstComeConflictException e) {
                    conflicts.incrementAndGet();
                    return false;
                } catch (BusinessException e) {
                    return false;
                } catch (Exception e) {
                    unexpected.add(e);
                    return false;
                }
            }));
        }
        start.countDown();
        int success = 0;
        for (Future<Boolean> future : futures) {
            if (future.get(120, TimeUnit.SECONDS)) {
                success++;
            }
        }
        pool.shutdown();
        return new Result(success, conflicts.get(), List.copyOf(unexpected));
    }

    private record Result(int success, int conflicts, List<Throwable> unexpected) {}

    // 트랜잭션 A 가 열린 채로 다른 트랜잭션을 먼저 커밋시키는 데 쓴다. 같은 스레드면 A 에 합류해 버린다.
    private void commitInOtherThread(Runnable work) {
        CompletableFuture.runAsync(work).join();
    }

    @Test
    @DisplayName("50명이 동시에 참여해도 정원을 넘지 않고 인원·신청·채팅 멤버가 맞는다")
    void neverExceedsCapacity() throws Exception {
        // given
        Long boardId = firstComeBoard(user(), 11);
        List<Callable<Boolean>> tasks = new ArrayList<>();
        users(50).forEach(userId -> tasks.add(confirm(userId, boardId)));

        // when
        Result result = runAll(tasks);

        // then
        assertThat(result.unexpected()).isEmpty();
        assertThat(result.success()).isBetween(1, 10);
        assertThat(currentPerson(boardId)).isEqualTo(1 + result.success());
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("경합이 심해도 자리가 남아 있는 동안에는 충돌로 거절하지 않는다")
    void neverRejectsWhileSeatsRemain() throws Exception {
        // given (전원이 자리를 얻을 수 있는 정원이라 거절이 있으면 곧 기준 위반이다)
        Long boardId = firstComeBoard(user(), 41);
        List<Callable<Boolean>> tasks = new ArrayList<>();
        users(40).forEach(userId -> tasks.add(confirm(userId, boardId)));

        // when
        Result result = runAll(tasks);

        // then
        assertThat(result.unexpected()).isEmpty();
        assertThat(result.conflicts()).isZero();
        assertThat(result.success()).isEqualTo(40);
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("작성자만 남은 글은 자리를 돌려줘도 인원이 줄지 않는다")
    void releaseKeepsWriterSeat() {
        // given
        Long boardId = firstComeBoard(user(), 5);

        // when
        boardCommandService.releaseFirstComeSeat(boardId);

        // then
        assertThat(currentPerson(boardId)).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 사용자가 동시에 두 번 참여하면 한 건만 확정되고 500 이 되지 않는다")
    void sameUserDoubleClick() throws Exception {
        // given
        Long boardId = firstComeBoard(user(), 5);
        Long applicant = user();

        // when
        Result result = runAll(List.of(confirm(applicant, boardId), confirm(applicant, boardId)));

        // then
        assertThat(result.unexpected()).isEmpty();
        assertThat(result.success()).isEqualTo(1);
        assertThat(enrollCount(boardId)).isEqualTo(1);
        assertThat(currentPerson(boardId)).isEqualTo(2);
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("유니크 위반이 아닌 무결성 오류는 이미 수락됨으로 응답하지 않는다")
    void nonUniqueIntegrityViolationIsNotAlreadyAccepted() {
        // given
        Long boardId = firstComeBoard(user(), 5);
        Long applicant = user();
        EnrollCreateCommand tooLong = new EnrollCreateCommand("a".repeat(256));

        // when & then
        assertThatThrownBy(() -> enrollCommandService.confirmFirstComeEnroll(applicant, boardId, tooLong))
                .isNotInstanceOf(EnrollAlreadyAcceptedException.class);
        assertThat(currentPerson(boardId)).isEqualTo(1);
    }

    @Test
    @DisplayName("정원이 찬 글에서 취소하면 다른 사람이 그 자리에 참여할 수 있다")
    void cancelReleasesSeat() {
        // given
        Long boardId = firstComeBoard(user(), 2);
        Long first = user();
        Long second = user();
        Long enrollId = enrollCommandService
                .confirmFirstComeEnroll(first, boardId, COMMAND)
                .enrollId();

        // when
        enrollCommandService.cancelFirstComeEnroll(first, enrollId);
        enrollCommandService.confirmFirstComeEnroll(second, boardId, COMMAND);

        // then
        assertThat(currentPerson(boardId)).isEqualTo(maxPerson(boardId));
        assertThat(activeMembers(boardId)).contains(second).doesNotContain(first);
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("참여와 취소가 섞여도 인원이 남은 신청 수와 맞는다")
    void mixedConfirmAndCancel() throws Exception {
        // given
        Long boardId = firstComeBoard(user(), 41);
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (Long userId : users(10)) {
            Long enrollId = enrollCommandService
                    .confirmFirstComeEnroll(userId, boardId, COMMAND)
                    .enrollId();
            tasks.add(cancel(userId, enrollId));
        }
        users(30).forEach(userId -> tasks.add(confirm(userId, boardId)));

        // when
        Result result = runAll(tasks);

        // then
        assertThat(result.unexpected()).isEmpty();
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("같은 신청을 동시에 여러 번 취소해도 자리는 하나만 돌아온다")
    void concurrentDoubleCancelReleasesOneSeat() throws Exception {
        // given
        Long boardId = firstComeBoard(user(), 5);
        Long staying = user();
        Long leaving = user();
        enrollCommandService.confirmFirstComeEnroll(staying, boardId, COMMAND);
        Long enrollId = enrollCommandService
                .confirmFirstComeEnroll(leaving, boardId, COMMAND)
                .enrollId();

        // when
        Result result =
                runAll(List.of(cancel(leaving, enrollId), cancel(leaving, enrollId), cancel(leaving, enrollId)));

        // then
        assertThat(result.unexpected()).isEmpty();
        assertThat(result.success()).isEqualTo(1);
        assertThat(currentPerson(boardId)).isEqualTo(2);
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("취소한 사람이 다시 참여하면 실패하고 자리를 쓰지 않는다")
    void rejoinFailsWithoutConsumingSeat() {
        // given
        Long boardId = firstComeBoard(user(), 5);
        Long applicant = user();
        Long enrollId = enrollCommandService
                .confirmFirstComeEnroll(applicant, boardId, COMMAND)
                .enrollId();
        enrollCommandService.cancelFirstComeEnroll(applicant, enrollId);

        // when & then
        assertThatThrownBy(() -> enrollCommandService.confirmFirstComeEnroll(applicant, boardId, COMMAND))
                .isInstanceOf(EnrollFirstComeRejoinNotAllowedException.class);
        assertThat(currentPerson(boardId)).isEqualTo(1);
        assertThat(enrollCount(boardId)).isZero();
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("사전 확인 뒤 자리가 다 차면 신청·채팅·알림까지 함께 롤백된다")
    void failureRollsBackAll() {
        // given
        Long writer = user();
        Long boardId = firstComeBoard(writer, 2);
        Long winner = user();
        Long applicant = user();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        // when & then (A 가 빈자리를 읽은 뒤 다른 사람이 마지막 자리를 잡는다)
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
                    boardJpaRepository.findById(boardId).orElseThrow();
                    commitInOtherThread(() -> enrollCommandService.confirmFirstComeEnroll(winner, boardId, COMMAND));
                    enrollFirstComeExecutor.confirm(applicant, boardId, COMMAND);
                }))
                .isInstanceOfAny(ConcurrencyFailureException.class, BoardFullException.class);
        assertThat(enrollCount(boardId)).isEqualTo(1);
        assertThat(notificationCount(boardId)).isEqualTo(1);
        assertThat(activeMembers(boardId)).contains(winner).doesNotContain(applicant);
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("글을 읽은 트랜잭션은 그사이 글이 삭제되면 확정을 커밋하지 못한다")
    void staleConfirmCannotCommitAfterDelete() {
        // given
        Long writer = user();
        Long boardId = firstComeBoard(writer, 5);
        Long applicant = user();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        // when & then
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
                    boardJpaRepository.findById(boardId).orElseThrow();
                    commitInOtherThread(() -> boardCommandService.deleteBoard(writer, boardId));
                    enrollFirstComeExecutor.confirm(applicant, boardId, COMMAND);
                }))
                .isInstanceOfAny(
                        ConcurrencyFailureException.class, BoardFullException.class, BoardNotFoundException.class);
        assertThat(enrollCount(boardId)).isZero();
    }

    @Test
    @DisplayName("삭제가 끝난 뒤 시작한 참여는 게시글 없음으로 실패한다")
    void confirmAfterDeleteRejected() {
        // given
        Long writer = user();
        Long boardId = firstComeBoard(writer, 5);
        Long applicant = user();
        boardCommandService.deleteBoard(writer, boardId);

        // when & then
        assertThatThrownBy(() -> enrollCommandService.confirmFirstComeEnroll(applicant, boardId, COMMAND))
                .isInstanceOf(BoardNotFoundException.class);
        assertThat(enrollCount(boardId)).isZero();
    }

    @Test
    @DisplayName("인원을 먼저 읽은 글 수정은 그사이 확정이 생기면 정원과 인원을 덮어쓰지 못한다")
    void staleEditCannotOverwriteSeats() {
        // given
        Long writer = user();
        Long boardId = firstComeBoard(writer, 21);
        List<Long> applicants = users(10);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        // when & then
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
                    Board stale = boardJpaRepository.findById(boardId).orElseThrow();
                    commitInOtherThread(() -> applicants.forEach(
                            applicant -> enrollCommandService.confirmFirstComeEnroll(applicant, boardId, COMMAND)));
                    stale.edit(writer, "t", "c", 5, 1L, 100L, true, null, null, true);
                }))
                .isInstanceOf(ConcurrencyFailureException.class);
        assertThat(maxPerson(boardId)).isEqualTo(21);
        assertThat(currentPerson(boardId)).isEqualTo(11);
        assertInvariants(boardId);
    }

    @Test
    @DisplayName("게시글이 삭제된 뒤에도 취소할 수 있다")
    void cancelAfterBoardDeleted() {
        // given
        Long writer = user();
        Long boardId = firstComeBoard(writer, 5);
        Long applicant = user();
        Long enrollId = enrollCommandService
                .confirmFirstComeEnroll(applicant, boardId, COMMAND)
                .enrollId();
        boardCommandService.deleteBoard(writer, boardId);

        // when & then
        assertThatCode(() -> enrollCommandService.cancelFirstComeEnroll(applicant, enrollId))
                .doesNotThrowAnyException();
        assertThat(enrollCount(boardId)).isZero();
    }

    @Test
    @DisplayName("차단으로 선착순 신청이 지워지면 자리와 채팅 멤버가 함께 돌아온다")
    void blockCleanupReleasesSeat() {
        // given
        Long writer = user();
        Long boardId = firstComeBoard(writer, 5);
        Long applicant = user();
        enrollCommandService.confirmFirstComeEnroll(applicant, boardId, COMMAND);

        // when
        enrollCommandService.deleteAcceptedEnrollsBetween(applicant, writer);

        // then
        assertThat(currentPerson(boardId)).isEqualTo(1);
        assertThat(activeMembers(boardId)).doesNotContain(applicant);
        assertInvariants(boardId);
    }
}
