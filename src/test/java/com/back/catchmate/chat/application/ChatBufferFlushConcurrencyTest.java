package com.back.catchmate.chat.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.back.catchmate.chat.domain.ChatRoom;
import com.back.catchmate.chat.domain.ChatRoomMember;
import com.back.catchmate.chat.domain.ReadSequence;
import com.back.catchmate.chat.infrastructure.ChatRoomMemberJpaRepository;
import com.back.catchmate.chat.infrastructure.ChatRoomMemberRepositoryImpl;
import com.back.catchmate.chat.infrastructure.ChatRoomRepositoryImpl;
import com.back.catchmate.global.config.data.JpaAuditingConfig;
import com.back.catchmate.global.config.data.QuerydslConfig;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// 잠금 순서가 어긋나면 드러나도록 서버 2대의 flush 를 같은 행 집합·서로 다른 순서로 동시에 돌린다.
// 사용자가 여러 방에 속해야 한다. 방마다 사용자가 달랐을 때는 인덱스 문제가 가려져 정렬만으로 통과했다.
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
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
class ChatBufferFlushConcurrencyTest {

    private static final int ROOM_COUNT = 40;
    private static final int MEMBERS_PER_ROOM = 8;
    private static final int USER_POOL = 60;
    private static final int ROUNDS = 80;
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);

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
    private ChatRoomMemberJpaRepository chatRoomMemberJpaRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("읽음 flush - 여러 방에 속한 사용자의 행을 서버 2대가 다른 순서로 넘겨도 데드락이 나지 않는다")
    void concurrentReadFlushDoesNotDeadlock() throws Exception {
        // given
        List<ReadSequence> members = seedMembers(1_000L);

        // when
        // 서버마다 드레인한 행 집합이 다르다. 전체 행을 넘기면 정렬만으로 순서가 같아져 인덱스 잠금 문제가 가려진다.
        List<Throwable> failures = runOnTwoServers(round -> {
            List<ReadSequence> shuffled = new ArrayList<>(members.stream()
                    .map(member -> new ReadSequence(member.chatRoomId(), member.userId(), (long) round + 1))
                    .toList());
            Collections.shuffle(shuffled);
            chatBufferFlushExecutor.flushReadSequences(shuffled.subList(0, shuffled.size() / 2));
        });

        // then
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("채팅방 flush - 서버 2대가 다른 순서로 넘겨도 데드락이 나지 않는다")
    void concurrentRoomFlushDoesNotDeadlock() throws Exception {
        // given
        List<Long> roomIds = new ArrayList<>();
        for (int board = 0; board < ROOM_COUNT; board++) {
            roomIds.add(chatRoomRepository.save(ChatRoom.create(2_000L + board)).getId());
        }

        // when
        List<Throwable> failures = runOnTwoServers(round -> {
            // HashMap 은 같은 키 집합이면 순서가 같아져 어긋남이 가려진다. 크기가 다른 맵끼리는 순서가 달라지므로 실제로도 일어난다.
            Map<Long, Long> sequenceByChatRoomId = new LinkedHashMap<>();
            List<Long> shuffled = new ArrayList<>(roomIds);
            Collections.shuffle(shuffled);
            shuffled.forEach(roomId -> sequenceByChatRoomId.put(roomId, (long) round + 1));
            chatBufferFlushExecutor.flushRoomSequences(sequenceByChatRoomId);
        });

        // then
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("읽음 flush - 알림 설정을 바꾸는 중에 flush 가 끝나도 읽음 위치가 되돌아가지 않는다")
    void notificationSettingChangeKeepsFlushedReadSequence() {
        // given
        ChatRoom room = chatRoomRepository.save(ChatRoom.create(3_000L));
        ChatRoomMember member = chatRoomMemberRepository.save(ChatRoomMember.create(room, 5L, 10L, NOW));
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        // when — 알림 설정 트랜잭션이 멤버를 읽은 뒤 커밋하기 전에 flush 가 먼저 커밋된다
        transaction.executeWithoutResult(status -> {
            chatRoomMemberJpaRepository.findById(member.getId()).orElseThrow().disableNotification();
            runInOtherThread(() ->
                    chatBufferFlushExecutor.flushReadSequences(List.of(new ReadSequence(room.getId(), 5L, 100L))));
        });

        // then
        ChatRoomMember saved =
                chatRoomMemberJpaRepository.findById(member.getId()).orElseThrow();
        assertThat(saved.getLastReadSequence()).isEqualTo(100L);
        assertThat(saved.isNotificationOn()).isFalse();
    }

    private List<ReadSequence> seedMembers(long firstBoardId) {
        Random random = new Random(42);
        List<ReadSequence> members = new ArrayList<>();
        for (int board = 0; board < ROOM_COUNT; board++) {
            ChatRoom room = chatRoomRepository.save(ChatRoom.create(firstBoardId + board));
            List<Long> users = new ArrayList<>();
            for (long user = 1; user <= USER_POOL; user++) {
                users.add(user);
            }
            Collections.shuffle(users, random);
            for (Long user : users.subList(0, MEMBERS_PER_ROOM)) {
                chatRoomMemberRepository.save(ChatRoomMember.create(room, user, 0L, NOW));
                members.add(new ReadSequence(room.getId(), user, 0L));
            }
        }
        return members;
    }

    // flush 는 실패해도 버퍼로 되돌려 재시도하는 구조라, 예외를 삼키지 않고 모아 돌려준다.
    private List<Throwable> runOnTwoServers(IntConsumer flush) throws Exception {
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        Callable<Void> server = () -> {
            for (int round = 0; round < ROUNDS; round++) {
                try {
                    flush.accept(round);
                } catch (RuntimeException e) {
                    failures.add(e);
                }
            }
            return null;
        };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<Void>> servers = List.of(executor.submit(server), executor.submit(server));
            for (Future<Void> running : servers) {
                running.get();
            }
        } finally {
            executor.shutdownNow();
        }
        return failures;
    }

    private static void runInOtherThread(Runnable task) {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(task).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            executor.shutdownNow();
        }
    }
}
