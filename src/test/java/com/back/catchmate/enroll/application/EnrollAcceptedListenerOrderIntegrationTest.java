package com.back.catchmate.enroll.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.inOrder;

import com.back.catchmate.CatchmateApplication;
import com.back.catchmate.board.application.BoardCommandService;
import com.back.catchmate.board.domain.Board;
import com.back.catchmate.board.infrastructure.BoardJpaRepository;
import com.back.catchmate.chat.application.ChatCommandService;
import com.back.catchmate.enroll.application.dto.command.EnrollCreateCommand;
import com.back.catchmate.enroll.application.dto.result.EnrollCreateResult;
import com.back.catchmate.notification.application.EnrollNotificationService;
import com.back.catchmate.user.domain.User;
import com.back.catchmate.user.infrastructure.UserJpaRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// 남은 boards 외래키와의 데드락을 피하려면 인원 UPDATE 가 첫 쓰기여야 해서, 실제 리스너 실행 순서로 확인한다.
@SpringBootTest(classes = CatchmateApplication.class)
@ActiveProfiles("first-come-it")
@Testcontainers(disabledWithoutDocker = true)
class EnrollAcceptedListenerOrderIntegrationTest {

    private static final LocalDateTime OPEN_AT = LocalDateTime.of(2020, 1, 1, 12, 0);
    private static final EnrollCreateCommand COMMAND = new EnrollCreateCommand("a");
    private static final int MAX_PERSON = 10;

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7.2").withExposedPorts(6379);

    @Autowired
    private EnrollCommandService enrollCommandService;

    @MockitoSpyBean
    private ChatCommandService chatCommandService;

    @Autowired
    private BoardJpaRepository boardJpaRepository;

    @Autowired
    private UserJpaRepository userJpaRepository;

    @MockitoSpyBean
    private BoardCommandService boardCommandService;

    @MockitoSpyBean
    private EnrollNotificationService enrollNotificationService;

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

    private Long firstComeBoard(Long writerId) {
        Long boardId = boardJpaRepository
                .save(Board.createFirstCome(
                        writerId, "t", "c", MAX_PERSON, 1L, 100L, true, null, null, true, OPEN_AT, OPEN_AT))
                .getId();
        chatCommandService.addBoardChatRoomMember(boardId, writerId);
        return boardId;
    }

    @Test
    @DisplayName("선착순 참여는 인원 UPDATE 를 채팅 입장·알림 저장보다 먼저 실행한다")
    void increasesCurrentPersonBeforeOtherWrites() {
        // given
        Long writerId = user();
        Long applicantId = user();
        Long boardId = firstComeBoard(writerId);

        // when
        EnrollCreateResult result = enrollCommandService.confirmFirstComeEnroll(applicantId, boardId, COMMAND);

        // then
        assertThat(result).isNotNull();
        InOrder order = inOrder(boardCommandService, chatCommandService, enrollNotificationService);
        then(boardCommandService).should(order).increaseCurrentPerson(boardId);
        then(chatCommandService).should(order).addBoardChatRoomMember(boardId, applicantId);
        then(enrollNotificationService)
                .should(order)
                .saveOnEnrollAccepted(any(), eq(boardId), eq(applicantId), eq(writerId));
    }
}
