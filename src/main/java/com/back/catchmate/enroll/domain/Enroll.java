package com.back.catchmate.enroll.domain;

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
import com.back.catchmate.global.persistence.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(
        name = "enrolls",
        uniqueConstraints = {
            @UniqueConstraint(
                    name = Enroll.UNIQUE_APPLICANT_BOARD,
                    columnNames = {"user_id", "board_id"})
        },
        indexes = {
            // 받은 신청 목록·대기 건수 뱃지(board_owner_id + accept_status) 용.
            @Index(name = "idx_enrolls_owner_status", columnList = "board_owner_id, accept_status"),
            // 게시글별 신청 조회용. uk_enroll_user_board 는 선행 컬럼이 user_id 라 board_id 단독 조회엔 못 쓴다.
            @Index(name = "idx_enrolls_board_status", columnList = "board_id, accept_status")
        })
public class Enroll extends BaseTimeEntity {
    public static final String UNIQUE_APPLICANT_BOARD = "uk_enroll_user_board";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "enroll_id")
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "board_id", nullable = false)
    private Long boardId;

    /** 게시글 작성자 ID — 생성 시점 board.userId 스냅샷. 권한 판단과 이벤트 값에 board 조회 없이 쓴다. */
    @Column(name = "board_owner_id", nullable = false)
    private Long boardOwnerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AcceptStatus acceptStatus;

    @Column
    private String description;

    @Column(nullable = false)
    private boolean newEnroll;

    // 취소 때 게시글을 조회하지 않고 자리 복구 대상을 가른다. primitive 라 ddl-auto: update 때 기존 행은 false 가 된다.
    @Column(nullable = false)
    private boolean firstCome;

    // Hibernate 는 전체 컬럼을 UPDATE 하므로, 먼저 읽어 둔 트랜잭션이 늦게 커밋하면 그사이 커밋된 수락을 덮어쓴다.
    // 수락과 거절·취소는 같은 컬럼·행을 다투므로 변경 컬럼만 쓰는 것으로는 막을 수 없어 충돌을 감지한다.
    @Version
    private long version;

    private Enroll(Long userId, Long boardId, Long boardOwnerId, String description) {
        this.userId = userId;
        this.boardId = boardId;
        this.boardOwnerId = boardOwnerId;
        this.description = description;
        this.acceptStatus = AcceptStatus.PENDING;
        this.newEnroll = true;
    }

    public static Enroll create(Long applicantId, Long boardId, Long boardWriterId, String description) {
        if (applicantId.equals(boardWriterId)) {
            throw new EnrollSelfNotAllowedException();
        }
        return new Enroll(applicantId, boardId, boardWriterId, description);
    }

    // 선착순 글은 승인을 거치지 않아, 승인 신청을 받으면 작성자 수락과 인원 규칙이 어긋난다.
    public static void verifyApprovalBoard(LocalDateTime firstComeOpenAt) {
        if (firstComeOpenAt != null) {
            throw new EnrollFirstComeOnlyException();
        }
    }

    // boardFull 은 읽은 시점의 값이라 빠른 거절용이다. 정원의 최종 판단은 게시글 인원 갱신이 한다.
    // 선착순은 작성자가 거절할 수 없어, 차단 관계면 여기서 막아야 채팅방에 들어오지 못한다.
    public static void verifyFirstComeEnterable(
            Long applicantId,
            Long boardWriterId,
            LocalDateTime firstComeOpenAt,
            boolean boardFull,
            boolean blocked,
            LocalDateTime now) {
        if (firstComeOpenAt == null) {
            throw new EnrollNotFirstComeBoardException();
        }
        if (applicantId.equals(boardWriterId)) {
            throw new EnrollSelfNotAllowedException();
        }
        if (blocked) {
            throw new EnrollFirstComeBlockedException();
        }
        if (now.isBefore(firstComeOpenAt)) {
            throw new EnrollFirstComeNotOpenException();
        }
        if (boardFull) {
            throw new EnrollFirstComeFullException();
        }
    }

    public static Enroll createFirstCome(Long applicantId, Long boardId, Long boardWriterId, String description) {
        Enroll enroll = create(applicantId, boardId, boardWriterId, description);
        enroll.acceptStatus = AcceptStatus.ACCEPTED;
        enroll.firstCome = true;
        return enroll;
    }

    // 같은 (신청자, 게시글) 신청이 이미 있으면 상태에 맞는 이유로 재신청을 막는다.
    public void preventReapply() {
        switch (acceptStatus) {
            case PENDING -> throw new EnrollAlreadyPendingException();
            case REJECTED -> throw new EnrollAlreadyRejectedException();
            case ACCEPTED -> throw new EnrollAlreadyAcceptedException();
            case CANCELLED -> throw new EnrollFirstComeRejoinNotAllowedException();
        }
    }

    // 행을 지우지 않고 상태로 남긴다. 지우면 재참여를 신청 기록으로 막을 수 없어 채팅방 재입장 규칙에 기대게 되고,
    // 그 거절은 게시글 인원 UPDATE 로 자리 락을 잡은 뒤에야 나온다.
    public void cancelFirstCome(Long requesterId) {
        verifyFirstComeCancelable(requesterId);
        this.acceptStatus = AcceptStatus.CANCELLED;
    }

    // 상태를 바꾸기 전에 자리부터 돌려줘야 하는 취소 흐름에서, 자리 반환보다 거절 사유가 먼저 드러나게 따로 연다.
    public void verifyFirstComeCancelable(Long requesterId) {
        verifyApplicant(requesterId);
        verifyFirstCome();
        if (acceptStatus == AcceptStatus.CANCELLED) {
            throw new EnrollAlreadyCancelledException();
        }
    }

    public void accept(Long requesterId) {
        verifyAcceptable(requesterId);
        this.acceptStatus = AcceptStatus.ACCEPTED;
    }

    // 상태를 바꾸기 전에 자리부터 차지해야 하는 수락 흐름에서, 자리 차지보다 거절 사유가 먼저 드러나게 따로 연다.
    public void verifyAcceptable(Long requesterId) {
        verifyBoardWriter(requesterId);
        if (acceptStatus == AcceptStatus.ACCEPTED) {
            throw new EnrollAlreadyAcceptedException();
        }
    }

    public void reject(Long requesterId) {
        verifyBoardWriter(requesterId);
        verifyNotFirstCome();
        if (acceptStatus == AcceptStatus.REJECTED) {
            throw new EnrollAlreadyRejectedException();
        }
        this.acceptStatus = AcceptStatus.REJECTED;
    }

    public void markAsRead(Long requesterId) {
        verifyBoardWriter(requesterId);
        this.newEnroll = false;
    }

    // 취소(삭제) 전 확인. 삭제는 리포지토리가 한다.
    public void verifyApplicant(Long requesterId) {
        if (!userId.equals(requesterId)) {
            throw new EnrollNotApplicantException();
        }
    }

    // 작성자 거절이나 일반 취소로 지우면 게시글 자리가 돌아오지 않는다.
    public void verifyNotFirstCome() {
        if (firstCome) {
            throw new EnrollFirstComeOnlyException();
        }
    }

    public void verifyFirstCome() {
        if (!firstCome) {
            throw new EnrollNotFirstComeBoardException();
        }
    }

    public void verifyParticipant(Long requesterId) {
        if (!userId.equals(requesterId) && !boardOwnerId.equals(requesterId)) {
            throw new EnrollNotParticipantException();
        }
    }

    /** 신청 시각 — BaseTimeEntity 의 createdAt 을 도메인 용어로 노출한다. */
    public LocalDateTime getRequestedAt() {
        return getCreatedAt();
    }

    private void verifyBoardWriter(Long requesterId) {
        if (!boardOwnerId.equals(requesterId)) {
            throw new EnrollNotBoardWriterException();
        }
    }
}
