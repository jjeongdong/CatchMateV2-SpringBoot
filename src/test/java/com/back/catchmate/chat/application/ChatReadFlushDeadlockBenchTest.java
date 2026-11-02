package com.back.catchmate.chat.application;

import com.back.catchmate.chat.domain.ChatRoom;
import com.back.catchmate.chat.domain.ChatRoomMember;
import com.back.catchmate.chat.domain.ReadSequence;
import com.back.catchmate.chat.infrastructure.ChatRoomMemberRepositoryImpl;
import com.back.catchmate.chat.infrastructure.ChatRoomRepositoryImpl;
import com.back.catchmate.global.config.data.JpaAuditingConfig;
import com.back.catchmate.global.config.data.QuerydslConfig;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// 수정 전(정렬·유니크 없음), 정렬만, 현재 코드(정렬 + 유니크)를 같은 부하로 비교한다.
// 서버 2대가 쉬지 않고 겹쳐 flush 하는 스트레스 조건이다. 운영 빈도가 아니라 방식 간 차이만 본다. ./gradlew benchTest 로만 돈다.
@Tag("bench")
@DataJpaTest(
        properties = {
            "spring.jpa.hibernate.ddl-auto=create-drop",
            "logging.level.org.hibernate.engine.jdbc.spi.SqlExceptionHelper=OFF"
        })
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ImportAutoConfiguration(JdbcTemplateAutoConfiguration.class)
@Import({
    QuerydslConfig.class,
    JpaAuditingConfig.class,
    ChatBufferFlushExecutor.class,
    ChatRoomRepositoryImpl.class,
    ChatRoomMemberRepositoryImpl.class
})
@Testcontainers(disabledWithoutDocker = true)
class ChatReadFlushDeadlockBenchTest {

    private static final Logger log = LoggerFactory.getLogger(ChatReadFlushDeadlockBenchTest.class);

    private static final int ROOM_COUNT = 200;
    private static final int MEMBERS_PER_ROOM = 8;
    private static final int USER_POOL = 300;
    private static final int BATCH_SIZE = 300;
    private static final int ROUNDS = 3;
    private static final long RUN_MILLIS = 15_000;
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);
    private static final String UPDATE_SQL =
            """
            UPDATE chat_room_members SET last_read_sequence = ?
            WHERE chat_room_id = ? AND user_id = ? AND left_at IS NULL AND last_read_sequence < ?
            """;

    // 데드락이 나면 트랜잭션 전체가 롤백되므로 예외 1건을 데드락 1건으로 센다.
    private record Result(long commits, long deadlocks) {}

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @Autowired
    private ChatBufferFlushExecutor chatBufferFlushExecutor;

    @Autowired
    private ChatRoomRepositoryImpl chatRoomRepository;

    @Autowired
    private ChatRoomMemberRepositoryImpl chatRoomMemberRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void compareFlushStrategies() throws Exception {
        List<ReadSequence> members = seedMembers();
        // 수정 전 스키마: FK 는 인덱스가 있어야 하므로 chat_room_id 단독 인덱스를 두고 유니크를 뺀다.
        jdbcTemplate.execute("ALTER TABLE chat_room_members ADD INDEX idx_lab_room (chat_room_id)");
        for (int round = 1; round <= ROUNDS; round++) {
            jdbcTemplate.execute("ALTER TABLE chat_room_members DROP INDEX uk_chat_room_members_room_user");
            Result shuffled = run(members, this::updateRowByRow);
            Result sortedOnly = run(members, batch -> updateRowByRow(sorted(batch)));
            jdbcTemplate.execute(
                    "ALTER TABLE chat_room_members ADD UNIQUE KEY uk_chat_room_members_room_user (chat_room_id, user_id)");
            Result current = run(members, chatBufferFlushExecutor::flushReadSequences);
            log.info(
                    "BENCH flush round={}, 수정전 데드락={}/커밋={}, 정렬만 데드락={}/커밋={}, 정렬+유니크 데드락={}/커밋={}",
                    round,
                    shuffled.deadlocks(),
                    shuffled.commits(),
                    sortedOnly.deadlocks(),
                    sortedOnly.commits(),
                    current.deadlocks(),
                    current.commits());
        }
    }

    private Result run(List<ReadSequence> members, Consumer<List<ReadSequence>> flush) throws Exception {
        AtomicLong sequence = new AtomicLong(jdbcSequenceStart());
        AtomicLong commits = new AtomicLong();
        AtomicLong deadlocks = new AtomicLong();
        long stopAt = System.currentTimeMillis() + RUN_MILLIS;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> servers = new ArrayList<>();
            for (int server = 0; server < 2; server++) {
                servers.add(executor.submit(() -> {
                    while (System.currentTimeMillis() < stopAt) {
                        long next = sequence.incrementAndGet();
                        List<ReadSequence> batch = new ArrayList<>(members.stream()
                                .map(member -> new ReadSequence(member.chatRoomId(), member.userId(), next))
                                .toList());
                        Collections.shuffle(batch);
                        try {
                            flush.accept(batch.subList(0, BATCH_SIZE));
                            commits.incrementAndGet();
                        } catch (ConcurrencyFailureException e) {
                            deadlocks.incrementAndGet();
                        }
                    }
                }));
            }
            for (Future<?> server : servers) {
                server.get();
            }
        } finally {
            executor.shutdownNow();
        }
        return new Result(commits.get(), deadlocks.get());
    }

    // 단조 증가 가드에 걸린 행은 값이 바뀌지 않아 비교가 왜곡되므로 회차마다 더 큰 시퀀스로 시작한다.
    private long jdbcSequenceStart() {
        Long max = jdbcTemplate.queryForObject("SELECT MAX(last_read_sequence) FROM chat_room_members", Long.class);
        return max != null ? max : 0L;
    }

    // 수정 전 동작과 같다: 넘겨받은 순서 그대로 한 트랜잭션에서 갱신한다.
    private void updateRowByRow(List<ReadSequence> batch) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (ReadSequence read : batch) {
                jdbcTemplate.update(UPDATE_SQL, read.sequence(), read.chatRoomId(), read.userId(), read.sequence());
            }
        });
    }

    private static List<ReadSequence> sorted(List<ReadSequence> batch) {
        List<ReadSequence> ordered = new ArrayList<>(batch);
        ordered.sort(Comparator.comparing(ReadSequence::chatRoomId).thenComparing(ReadSequence::userId));
        return ordered;
    }

    private List<ReadSequence> seedMembers() {
        Random random = new Random(1);
        List<ReadSequence> members = new ArrayList<>();
        List<Long> users = new ArrayList<>();
        for (long user = 1; user <= USER_POOL; user++) {
            users.add(user);
        }
        for (int board = 0; board < ROOM_COUNT; board++) {
            ChatRoom room = chatRoomRepository.save(ChatRoom.create(10_000L + board));
            Collections.shuffle(users, random);
            for (Long user : users.subList(0, MEMBERS_PER_ROOM)) {
                chatRoomMemberRepository.save(ChatRoomMember.create(room, user, 0L, NOW));
                members.add(new ReadSequence(room.getId(), user, 0L));
            }
        }
        return members;
    }
}
