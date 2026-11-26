package com.back.catchmate.enroll.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.back.catchmate.CatchmateApplication;
import com.back.catchmate.board.domain.Board;
import com.back.catchmate.board.infrastructure.BoardJpaRepository;
import com.back.catchmate.chat.application.ChatCommandService;
import com.back.catchmate.enroll.application.dto.command.EnrollCreateCommand;
import com.back.catchmate.user.domain.User;
import com.back.catchmate.user.infrastructure.UserJpaRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// 운영 DB 에는 엔티티를 ID 참조로 바꾸기 전에 생긴 boards 외래키가 남아 있을 수 있다 (ddl-auto: update 는 지우지 않는다).
// 외래키가 있으면 자식 INSERT 가 게시글 행에 공유 락을 잡으므로, 인원 UPDATE 가 그보다 늦으면 동시 요청끼리 데드락이 난다.
@SpringBootTest(classes = CatchmateApplication.class)
@ActiveProfiles("first-come-it")
@Testcontainers(disabledWithoutDocker = true)
class EnrollSeatForeignKeyDeadlockIntegrationTest {

    private static final LocalDateTime OPEN_AT = LocalDateTime.of(2020, 1, 1, 12, 0);
    private static final EnrollCreateCommand COMMAND = new EnrollCreateCommand("a");
    private static final List<String> CHILD_TABLES = List.of("enrolls", "notifications");

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7.2").withExposedPorts(6379);

    @Autowired
    private EnrollCommandService enrollCommandService;

    @Autowired
    private ChatCommandService chatCommandService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private BoardJpaRepository boardJpaRepository;

    @Autowired
    private UserJpaRepository userJpaRepository;

    @BeforeEach
    void addLegacyForeignKeys() {
        for (String table : CHILD_TABLES) {
            Integer existing = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS"
                            + " WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = ?",
                    Integer.class,
                    "fk_legacy_" + table + "_board");
            if (existing == 0) {
                jdbcTemplate.execute("ALTER TABLE " + table + " ADD CONSTRAINT fk_legacy_" + table
                        + "_board FOREIGN KEY (board_id) REFERENCES boards (board_id)");
            }
        }
    }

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

    private Long firstComeBoard(Long writerId, int maxPerson) {
        Long boardId = boardJpaRepository
                .save(Board.createFirstCome(
                        writerId, "t", "c", maxPerson, 1L, 100L, true, null, null, true, OPEN_AT, OPEN_AT))
                .getId();
        chatCommandService.addBoardChatRoomMember(boardId, writerId);
        return boardId;
    }

    private Long approvalBoard(Long writerId, int maxPerson) {
        Long boardId = boardJpaRepository
                .save(Board.create(
                        writerId, "t", "c", maxPerson, 1L, 100L, true, null, null, true, LocalDateTime.now()))
                .getId();
        chatCommandService.addBoardChatRoomMember(boardId, writerId);
        return boardId;
    }

    private int currentPerson(Long boardId) {
        return jdbcTemplate.queryForObject(
                "SELECT current_person FROM boards WHERE board_id = ?", Integer.class, boardId);
    }

    // 자리가 충분한 조건이라 거절(409)도 데드락(500)도 모두 실패다.
    private List<Throwable> runAll(List<Callable<Void>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        List<Future<?>> futures = new ArrayList<>();
        for (Callable<Void> task : tasks) {
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    task.call();
                } catch (Exception e) {
                    failures.add(e);
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get(120, TimeUnit.SECONDS);
        }
        pool.shutdown();
        return List.copyOf(failures);
    }

    @Test
    @DisplayName("외래키가 있어도 동시 선착순 참여가 데드락 없이 모두 성공한다")
    void concurrentConfirmWithForeignKey() throws Exception {
        // given
        Long boardId = firstComeBoard(user(), 41);
        List<Callable<Void>> tasks = new ArrayList<>();
        users(40)
                .forEach(userId -> tasks.add(() -> {
                    enrollCommandService.confirmFirstComeEnroll(userId, boardId, COMMAND);
                    return null;
                }));

        // when
        List<Throwable> failures = runAll(tasks);

        // then
        assertThat(failures).isEmpty();
        assertThat(currentPerson(boardId)).isEqualTo(41);
    }

    @Test
    @DisplayName("외래키가 있어도 동시 선착순 취소가 데드락 없이 모두 성공한다")
    void concurrentCancelWithForeignKey() throws Exception {
        // given
        Long boardId = firstComeBoard(user(), 21);
        List<Callable<Void>> tasks = new ArrayList<>();
        for (Long userId : users(20)) {
            Long enrollId = enrollCommandService
                    .confirmFirstComeEnroll(userId, boardId, COMMAND)
                    .enrollId();
            tasks.add(() -> {
                enrollCommandService.cancelFirstComeEnroll(userId, enrollId);
                return null;
            });
        }

        // when
        List<Throwable> failures = runAll(tasks);

        // then
        assertThat(failures).isEmpty();
        assertThat(currentPerson(boardId)).isEqualTo(1);
    }

    @Test
    @DisplayName("외래키가 있어도 같은 글의 신청을 동시에 수락하면 데드락 없이 모두 성공한다")
    void concurrentAcceptWithForeignKey() throws Exception {
        // given
        Long writerId = user();
        Long boardId = approvalBoard(writerId, 21);
        List<Callable<Void>> tasks = new ArrayList<>();
        for (Long userId : users(20)) {
            Long enrollId =
                    enrollCommandService.createEnroll(userId, boardId, COMMAND).enrollId();
            tasks.add(() -> {
                enrollCommandService.acceptEnroll(writerId, enrollId);
                return null;
            });
        }

        // when
        List<Throwable> failures = runAll(tasks);

        // then
        assertThat(failures).isEmpty();
        assertThat(currentPerson(boardId)).isEqualTo(21);
    }
}
