package com.back.catchmate.enroll.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;

import com.back.catchmate.board.application.BoardQueryApi;
import com.back.catchmate.board.application.dto.api.BoardInfo;
import com.back.catchmate.board.domain.Board;
import com.back.catchmate.board.fixture.BoardFixture;
import com.back.catchmate.enroll.application.dto.command.EnrollCreateCommand;
import com.back.catchmate.enroll.domain.AcceptStatus;
import com.back.catchmate.enroll.domain.Enroll;
import com.back.catchmate.enroll.domain.EnrollRepository;
import com.back.catchmate.enroll.domain.event.EnrollAcceptedEvent;
import com.back.catchmate.enroll.domain.event.EnrollCancelledEvent;
import com.back.catchmate.enroll.domain.event.EnrollFirstComeCancelledEvent;
import com.back.catchmate.enroll.domain.event.EnrollSeatClaimedEvent;
import com.back.catchmate.enroll.domain.exception.EnrollAlreadyPendingException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeBlockedException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeFullException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeNotOpenException;
import com.back.catchmate.enroll.domain.exception.EnrollNotApplicantException;
import com.back.catchmate.enroll.domain.exception.EnrollNotFirstComeBoardException;
import com.back.catchmate.enroll.fixture.EnrollFixture;
import com.back.catchmate.user.application.UserQueryApi;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class EnrollFirstComeExecutorTest {

    private static final Long APPLICANT = 1L;
    private static final Long WRITER = 2L;
    private static final Long BOARD = 10L;

    @Mock
    private EnrollRepository enrollRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private UserQueryApi userQueryApi;

    @Mock
    private BoardQueryApi boardQueryApi;

    @InjectMocks
    private EnrollFirstComeExecutor executor;

    private static BoardInfo openBoard() {
        return BoardInfo.from(
                BoardFixture.firstCome(BOARD, WRITER, LocalDateTime.now().minusMinutes(1)));
    }

    private void assertRejected(Class<? extends Throwable> expected) {
        assertThatThrownBy(() -> executor.confirm(APPLICANT, BOARD, new EnrollCreateCommand("d")))
                .isInstanceOf(expected);
        then(enrollRepository).should(never()).saveFirstCome(any(Enroll.class));
    }

    private static Enroll firstCome() {
        Enroll enroll = Enroll.createFirstCome(APPLICANT, BOARD, WRITER, "d");
        ReflectionTestUtils.setField(enroll, "id", 100L);
        return enroll;
    }

    @Test
    @DisplayName("참여하면 자리를 먼저 차지한 뒤 확정 상태로 저장하고 수락 이벤트를 낸다")
    void confirmSavesAcceptedAndPublishes() {
        // given
        given(boardQueryApi.getPublishedInfo(BOARD)).willReturn(openBoard());
        given(enrollRepository.findByApplicantIdAndBoardId(APPLICANT, BOARD)).willReturn(Optional.empty());
        given(enrollRepository.saveFirstCome(any(Enroll.class))).willReturn(firstCome());

        // when
        executor.confirm(APPLICANT, BOARD, new EnrollCreateCommand("d"));

        // then
        ArgumentCaptor<Enroll> saved = ArgumentCaptor.forClass(Enroll.class);
        InOrder order = inOrder(eventPublisher, enrollRepository);
        then(eventPublisher).should(order).publishEvent(new EnrollSeatClaimedEvent(BOARD));
        then(enrollRepository).should(order).saveFirstCome(saved.capture());
        then(eventPublisher).should(order).publishEvent(new EnrollAcceptedEvent(100L, BOARD, APPLICANT, WRITER));
        assertThat(saved.getValue().getAcceptStatus()).isEqualTo(AcceptStatus.ACCEPTED);
    }

    @Test
    @DisplayName("마감된 글이면 저장하지 않는다")
    void confirmStopsWhenFull() {
        // given
        Board board = BoardFixture.firstCome(BOARD, WRITER, LocalDateTime.now().minusMinutes(1));
        ReflectionTestUtils.setField(board, "currentPerson", board.getMaxPerson());
        given(boardQueryApi.getPublishedInfo(BOARD)).willReturn(BoardInfo.from(board));

        // when & then
        assertRejected(EnrollFirstComeFullException.class);
    }

    @Test
    @DisplayName("오픈 전이면 저장하지 않는다")
    void confirmStopsBeforeOpen() {
        // given
        given(boardQueryApi.getPublishedInfo(BOARD))
                .willReturn(BoardInfo.from(BoardFixture.firstCome(
                        BOARD, WRITER, LocalDateTime.now().plusHours(1))));

        // when & then
        assertRejected(EnrollFirstComeNotOpenException.class);
    }

    @Test
    @DisplayName("작성자가 나를 차단했으면 참여할 수 없다")
    void confirmStopsWhenWriterBlockedMe() {
        // given
        given(boardQueryApi.getPublishedInfo(BOARD)).willReturn(openBoard());
        given(userQueryApi.isBlocked(WRITER, APPLICANT)).willReturn(true);

        // when & then
        assertRejected(EnrollFirstComeBlockedException.class);
    }

    @Test
    @DisplayName("내가 작성자를 차단했어도 참여할 수 없다")
    void confirmStopsWhenIBlockedWriter() {
        // given
        given(boardQueryApi.getPublishedInfo(BOARD)).willReturn(openBoard());
        given(userQueryApi.isBlocked(WRITER, APPLICANT)).willReturn(false);
        given(userQueryApi.isBlocked(APPLICANT, WRITER)).willReturn(true);

        // when & then
        assertRejected(EnrollFirstComeBlockedException.class);
    }

    @Test
    @DisplayName("이미 신청이 있으면 저장하지 않는다")
    void confirmStopsOnExistingEnroll() {
        // given
        given(boardQueryApi.getPublishedInfo(BOARD)).willReturn(openBoard());
        given(enrollRepository.findByApplicantIdAndBoardId(APPLICANT, BOARD))
                .willReturn(Optional.of(EnrollFixture.pending(100L, APPLICANT, BOARD, WRITER)));

        // when & then
        assertRejected(EnrollAlreadyPendingException.class);
    }

    @Test
    @DisplayName("취소하면 신청을 지우지 않고 취소 상태로 남기며 일반 취소 알림과 자리 복구 이벤트를 모두 낸다")
    void cancelMarksCancelledAndPublishesBoth() {
        // given
        Enroll enroll = firstCome();
        given(enrollRepository.getById(100L)).willReturn(enroll);

        // when
        executor.cancel(APPLICANT, 100L);

        // then
        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.CANCELLED);
        then(enrollRepository).should(never()).delete(enroll);
        then(eventPublisher).should().publishEvent(new EnrollCancelledEvent(100L, BOARD, APPLICANT, WRITER));
        then(eventPublisher).should().publishEvent(new EnrollFirstComeCancelledEvent(100L, BOARD, APPLICANT, WRITER));
    }

    @Test
    @DisplayName("다른 사람의 선착순 신청은 취소할 수 없다")
    void cancelRejectsOtherUser() {
        // given
        Enroll enroll = firstCome();
        given(enrollRepository.getById(100L)).willReturn(enroll);

        // when & then
        assertThatThrownBy(() -> executor.cancel(WRITER, 100L)).isInstanceOf(EnrollNotApplicantException.class);
        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.ACCEPTED);
    }

    @Test
    @DisplayName("승인제 신청은 선착순 취소로 바꿀 수 없다")
    void cancelRejectsApprovalEnroll() {
        // given
        Enroll enroll = EnrollFixture.pending(100L, APPLICANT, BOARD, WRITER);
        given(enrollRepository.getById(100L)).willReturn(enroll);

        // when & then
        assertThatThrownBy(() -> executor.cancel(APPLICANT, 100L)).isInstanceOf(EnrollNotFirstComeBoardException.class);
        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.PENDING);
    }
}
