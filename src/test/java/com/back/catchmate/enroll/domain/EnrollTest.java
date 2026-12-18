package com.back.catchmate.enroll.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.back.catchmate.enroll.domain.exception.EnrollAlreadyAcceptedException;
import com.back.catchmate.enroll.domain.exception.EnrollAlreadyCancelledException;
import com.back.catchmate.enroll.domain.exception.EnrollAlreadyPendingException;
import com.back.catchmate.enroll.domain.exception.EnrollAlreadyRejectedException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeBlockedException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeFullException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeNotOpenException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeOnlyException;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeRejoinNotAllowedException;
import com.back.catchmate.enroll.domain.exception.EnrollNotApplicantException;
import com.back.catchmate.enroll.domain.exception.EnrollNotBoardWriterException;
import com.back.catchmate.enroll.domain.exception.EnrollNotFirstComeBoardException;
import com.back.catchmate.enroll.domain.exception.EnrollNotParticipantException;
import com.back.catchmate.enroll.domain.exception.EnrollSelfNotAllowedException;
import com.back.catchmate.enroll.fixture.EnrollFixture;
import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class EnrollTest {

    private static final Long APPLICANT = 1L;
    private static final Long WRITER = 2L;
    private static final Long STRANGER = 3L;

    private static final LocalDateTime OPEN_AT = LocalDateTime.of(2026, 10, 1, 12, 0);

    private static Enroll pending() {
        return EnrollFixture.pending(100L, APPLICANT, 10L, WRITER);
    }

    @Test
    @DisplayName("신청하면 대기 상태의 새 신청이다")
    void create() {
        Enroll enroll = Enroll.create(APPLICANT, 10L, WRITER, "같이 가요");

        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.PENDING);
        assertThat(enroll.isNewEnroll()).isTrue();
        assertThat(enroll.getBoardOwnerId()).isEqualTo(WRITER);
    }

    @Test
    @DisplayName("자기 게시글에는 신청할 수 없다")
    void createRejectsOwnBoard() {
        assertThatThrownBy(() -> Enroll.create(WRITER, 10L, WRITER, "d"))
                .isInstanceOf(EnrollSelfNotAllowedException.class);
    }

    @Test
    @DisplayName("작성자만 수락할 수 있고, 이미 수락했으면 다시 수락할 수 없다")
    void accept() {
        // given
        Enroll enroll = pending();

        // when & then
        assertThatThrownBy(() -> enroll.accept(APPLICANT)).isInstanceOf(EnrollNotBoardWriterException.class);
        enroll.accept(WRITER);
        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.ACCEPTED);
        assertThatThrownBy(() -> enroll.accept(WRITER)).isInstanceOf(EnrollAlreadyAcceptedException.class);
    }

    @Test
    @DisplayName("수락 가능 여부 확인은 수락과 같은 규칙으로 막고 상태를 바꾸지 않는다")
    void verifyAcceptable() {
        // given
        Enroll enroll = pending();

        // when & then
        assertThatThrownBy(() -> enroll.verifyAcceptable(APPLICANT)).isInstanceOf(EnrollNotBoardWriterException.class);
        enroll.verifyAcceptable(WRITER);
        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.PENDING);
        enroll.accept(WRITER);
        assertThatThrownBy(() -> enroll.verifyAcceptable(WRITER)).isInstanceOf(EnrollAlreadyAcceptedException.class);
    }

    @Test
    @DisplayName("거절된 신청도 수락할 수 있다 (옛 동작)")
    void acceptAfterReject() {
        Enroll enroll = pending();
        enroll.reject(WRITER);

        enroll.accept(WRITER);

        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.ACCEPTED);
    }

    @Test
    @DisplayName("작성자만 거절할 수 있고, 이미 거절했으면 다시 거절할 수 없다")
    void reject() {
        Enroll enroll = pending();

        assertThatThrownBy(() -> enroll.reject(STRANGER)).isInstanceOf(EnrollNotBoardWriterException.class);
        enroll.reject(WRITER);
        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.REJECTED);
        assertThatThrownBy(() -> enroll.reject(WRITER)).isInstanceOf(EnrollAlreadyRejectedException.class);
    }

    @Test
    @DisplayName("작성자가 읽으면 새 신청 표시가 꺼진다")
    void markAsRead() {
        Enroll enroll = pending();

        assertThatThrownBy(() -> enroll.markAsRead(APPLICANT)).isInstanceOf(EnrollNotBoardWriterException.class);
        enroll.markAsRead(WRITER);
        assertThat(enroll.isNewEnroll()).isFalse();
    }

    @Test
    @DisplayName("상태별로 재신청을 막는다")
    void preventReapply() {
        Enroll pending = pending();
        Enroll rejected = pending();
        rejected.reject(WRITER);
        Enroll accepted = pending();
        accepted.accept(WRITER);

        assertThatThrownBy(pending::preventReapply).isInstanceOf(EnrollAlreadyPendingException.class);
        assertThatThrownBy(rejected::preventReapply).isInstanceOf(EnrollAlreadyRejectedException.class);
        assertThatThrownBy(accepted::preventReapply).isInstanceOf(EnrollAlreadyAcceptedException.class);
    }

    @Test
    @DisplayName("취소한 선착순 참여가 있으면 다시 참여할 수 없다")
    void preventReapplyAfterFirstComeCancel() {
        // given
        Enroll cancelled = Enroll.createFirstCome(APPLICANT, 10L, WRITER, "같이 가요");
        cancelled.cancelFirstCome(APPLICANT);

        // when & then
        assertThatThrownBy(cancelled::preventReapply).isInstanceOf(EnrollFirstComeRejoinNotAllowedException.class);
    }

    @Test
    @DisplayName("신청자만 취소할 수 있고, 신청자·작성자만 상세를 볼 수 있다")
    void verifyApplicantAndParticipant() {
        Enroll enroll = pending();

        assertThatCode(() -> enroll.verifyApplicant(APPLICANT)).doesNotThrowAnyException();
        assertThatThrownBy(() -> enroll.verifyApplicant(WRITER)).isInstanceOf(EnrollNotApplicantException.class);
        assertThatCode(() -> enroll.verifyParticipant(WRITER)).doesNotThrowAnyException();
        assertThatThrownBy(() -> enroll.verifyParticipant(STRANGER)).isInstanceOf(EnrollNotParticipantException.class);
    }

    @Nested
    @DisplayName("선착순 참여 사전 확인")
    class VerifyFirstComeEnterable {
        @Test
        @DisplayName("오픈 시각 정각이면 통과한다")
        void enterableAtOpenTime() {
            assertThatCode(() -> Enroll.verifyFirstComeEnterable(APPLICANT, WRITER, OPEN_AT, false, false, OPEN_AT))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("오픈 1초 전에는 참여할 수 없다")
        void throwsBeforeOpen() {
            assertThatThrownBy(() -> Enroll.verifyFirstComeEnterable(
                            APPLICANT, WRITER, OPEN_AT, false, false, OPEN_AT.minusSeconds(1)))
                    .isInstanceOf(EnrollFirstComeNotOpenException.class);
        }

        @Test
        @DisplayName("승인제 게시글에는 선착순 참여할 수 없다")
        void throwsOnApprovalBoard() {
            assertThatThrownBy(() -> Enroll.verifyFirstComeEnterable(APPLICANT, WRITER, null, false, false, OPEN_AT))
                    .isInstanceOf(EnrollNotFirstComeBoardException.class);
        }

        @Test
        @DisplayName("자기 글에는 참여할 수 없다")
        void throwsOnSelf() {
            assertThatThrownBy(() -> Enroll.verifyFirstComeEnterable(WRITER, WRITER, OPEN_AT, false, false, OPEN_AT))
                    .isInstanceOf(EnrollSelfNotAllowedException.class);
        }

        @Test
        @DisplayName("작성자와 차단 관계면 참여할 수 없다")
        void throwsWhenBlocked() {
            assertThatThrownBy(() -> Enroll.verifyFirstComeEnterable(APPLICANT, WRITER, OPEN_AT, false, true, OPEN_AT))
                    .isInstanceOf(EnrollFirstComeBlockedException.class);
        }

        @Test
        @DisplayName("마감된 글에는 참여할 수 없다")
        void throwsWhenFull() {
            assertThatThrownBy(() -> Enroll.verifyFirstComeEnterable(APPLICANT, WRITER, OPEN_AT, true, false, OPEN_AT))
                    .isInstanceOf(EnrollFirstComeFullException.class);
        }
    }

    @Test
    @DisplayName("선착순 참여는 바로 확정된다")
    void createFirstComeAccepted() {
        Enroll enroll = Enroll.createFirstCome(APPLICANT, 10L, WRITER, "같이 가요");

        assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.ACCEPTED);
        assertThat(enroll.isFirstCome()).isTrue();
    }

    @Test
    @DisplayName("승인제 신청은 선착순이 아니다")
    void approvalEnrollIsNotFirstCome() {
        assertThat(pending().isFirstCome()).isFalse();
    }

    @Test
    @DisplayName("선착순 신청은 작성자가 거절할 수 없다")
    void cannotRejectFirstCome() {
        Enroll enroll = Enroll.createFirstCome(APPLICANT, 10L, WRITER, "같이 가요");

        assertThatThrownBy(() -> enroll.reject(WRITER)).isInstanceOf(EnrollFirstComeOnlyException.class);
    }

    @Test
    @DisplayName("선착순 글에는 승인 신청을 할 수 없다")
    void verifyApprovalBoardRejectsFirstCome() {
        assertThatThrownBy(() -> Enroll.verifyApprovalBoard(OPEN_AT)).isInstanceOf(EnrollFirstComeOnlyException.class);
        assertThatCode(() -> Enroll.verifyApprovalBoard(null)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("선착순 취소는 선착순 신청에만, 일반 취소는 승인제 신청에만 쓸 수 있다")
    void verifyFirstComeKind() {
        Enroll firstCome = Enroll.createFirstCome(APPLICANT, 10L, WRITER, "같이 가요");

        assertThatCode(firstCome::verifyFirstCome).doesNotThrowAnyException();
        assertThatThrownBy(firstCome::verifyNotFirstCome).isInstanceOf(EnrollFirstComeOnlyException.class);
        assertThatThrownBy(pending()::verifyFirstCome).isInstanceOf(EnrollNotFirstComeBoardException.class);
        assertThatCode(pending()::verifyNotFirstCome).doesNotThrowAnyException();
    }

    @Nested
    @DisplayName("선착순 참여 취소")
    class CancelFirstCome {
        @Test
        @DisplayName("신청자가 취소하면 행을 지우지 않고 취소 상태가 된다")
        void cancels() {
            // given
            Enroll enroll = Enroll.createFirstCome(APPLICANT, 10L, WRITER, "같이 가요");

            // when
            enroll.cancelFirstCome(APPLICANT);

            // then
            assertThat(enroll.getAcceptStatus()).isEqualTo(AcceptStatus.CANCELLED);
        }

        @Test
        @DisplayName("다른 사람의 참여는 취소할 수 없다")
        void throwsWhenRequesterIsNotApplicant() {
            // given
            Enroll enroll = Enroll.createFirstCome(APPLICANT, 10L, WRITER, "같이 가요");

            // when & then
            assertThatThrownBy(() -> enroll.cancelFirstCome(WRITER)).isInstanceOf(EnrollNotApplicantException.class);
        }

        @Test
        @DisplayName("승인제 신청은 선착순 취소로 바꿀 수 없다")
        void throwsWhenApprovalEnroll() {
            // given
            Enroll enroll = pending();

            // when & then
            assertThatThrownBy(() -> enroll.cancelFirstCome(APPLICANT))
                    .isInstanceOf(EnrollNotFirstComeBoardException.class);
        }

        @Test
        @DisplayName("이미 취소한 참여는 다시 취소할 수 없다")
        void throwsWhenAlreadyCancelled() {
            // given
            Enroll enroll = Enroll.createFirstCome(APPLICANT, 10L, WRITER, "같이 가요");
            enroll.cancelFirstCome(APPLICANT);

            // when & then
            assertThatThrownBy(() -> enroll.cancelFirstCome(APPLICANT))
                    .isInstanceOf(EnrollAlreadyCancelledException.class);
        }
    }
}
