package com.back.catchmate.enroll.application;

import com.back.catchmate.board.application.BoardQueryApi;
import com.back.catchmate.board.application.dto.api.BoardInfo;
import com.back.catchmate.enroll.application.dto.command.EnrollCreateCommand;
import com.back.catchmate.enroll.application.dto.result.EnrollCreateResult;
import com.back.catchmate.enroll.domain.Enroll;
import com.back.catchmate.enroll.domain.EnrollRepository;
import com.back.catchmate.enroll.domain.event.EnrollAcceptedEvent;
import com.back.catchmate.enroll.domain.event.EnrollCancelledEvent;
import com.back.catchmate.enroll.domain.event.EnrollFirstComeCancelledEvent;
import com.back.catchmate.enroll.domain.event.EnrollSeatClaimedEvent;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeConflictException;
import com.back.catchmate.global.error.BusinessException;
import com.back.catchmate.user.application.UserQueryApi;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Recover;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 선착순 참여·취소의 트랜잭션과 재시도 경계. {@code @Retryable} 이 {@code @Transactional} 바깥에서 감싸도록 별도 빈으로 나눴다.
 *
 * <p>수락과 같은 이벤트를 써서 인원·채팅·알림을 한 트랜잭션에서 처리한다. 정원은 게시글의 원자적 UPDATE 가 최종 판정하며,
 * 그 UPDATE 가 트랜잭션의 첫 쓰기가 되도록 자리 차지 이벤트를 신청 저장 전에 낸다.
 * {@link ConcurrencyFailureException} 은 락 대기 초과, 데드락, 취소의 버전 충돌을 포함하며 모두 새 트랜잭션에서 다시 판단하면 된다.
 */
@Service
@RequiredArgsConstructor
public class EnrollFirstComeExecutor {
    private final EnrollRepository enrollRepository;
    private final UserQueryApi userQueryApi;
    private final BoardQueryApi boardQueryApi;
    private final ApplicationEventPublisher eventPublisher;

    // notRecoverable: 비즈니스 예외가 ExhaustedRetryException 으로 감싸여 500 이 되지 않게 그대로 던진다.
    @Retryable(
            retryFor = ConcurrencyFailureException.class,
            notRecoverable = BusinessException.class,
            maxAttempts = 3,
            backoff = @Backoff(delay = 50, multiplier = 2),
            recover = "recoverConfirm")
    @Transactional
    public EnrollCreateResult confirm(Long userId, Long boardId, EnrollCreateCommand command) {
        userQueryApi.getInfo(userId);
        BoardInfo board = boardQueryApi.getPublishedInfo(boardId);
        boolean blocked =
                userQueryApi.isBlocked(board.userId(), userId) || userQueryApi.isBlocked(userId, board.userId());
        // 읽은 인원은 마감 요청을 쓰기 없이 빨리 돌려보내는 용도다. 정원의 최종 판단은 원자적 UPDATE 가 한다.
        Enroll.verifyFirstComeEnterable(
                userId,
                board.userId(),
                board.firstComeOpenAt(),
                board.currentPerson() >= board.maxPerson(),
                blocked,
                LocalDateTime.now());
        enrollRepository.findByApplicantIdAndBoardId(userId, boardId).ifPresent(Enroll::preventReapply);
        // 신청 INSERT 보다 먼저 자리를 차지한다. 순서가 반대면 boards 외래키의 공유 락 때문에 동시 참여끼리 데드락이 난다.
        eventPublisher.publishEvent(new EnrollSeatClaimedEvent(boardId));
        Enroll enroll = enrollRepository.saveFirstCome(
                Enroll.createFirstCome(userId, boardId, board.userId(), command.description()));
        eventPublisher.publishEvent(new EnrollAcceptedEvent(enroll.getId(), boardId, userId, board.userId()));
        return EnrollCreateResult.from(enroll);
    }

    @Retryable(
            retryFor = ConcurrencyFailureException.class,
            notRecoverable = BusinessException.class,
            maxAttempts = 3,
            backoff = @Backoff(delay = 50, multiplier = 2),
            recover = "recoverCancel")
    @Transactional
    public void cancel(Long userId, Long enrollId) {
        Enroll enroll = enrollRepository.getById(enrollId);
        enroll.verifyFirstComeCancelable(userId);
        eventPublisher.publishEvent(
                new EnrollCancelledEvent(enrollId, enroll.getBoardId(), enroll.getUserId(), enroll.getBoardOwnerId()));
        // 자리 반환(게시글 인원 UPDATE)이 트랜잭션의 첫 쓰기여야 한다. 상태를 먼저 바꾸면 (board_id, accept_status) 인덱스
        // 항목이 바뀌어 남은 boards 외래키 검사가 게시글 행 공유 락을 먼저 잡고, 동시 취소끼리 데드락이 난다.
        eventPublisher.publishEvent(new EnrollFirstComeCancelledEvent(
                enrollId, enroll.getBoardId(), enroll.getUserId(), enroll.getBoardOwnerId()));
        // 인원 UPDATE 가 영속성 컨텍스트를 비워(clearAutomatically) 앞서 읽은 신청은 분리됐다. 다시 읽어야 변경이 저장된다.
        // 같은 트랜잭션의 일관된 읽기라 버전은 처음 읽은 값이고, 그사이 다른 취소가 커밋했으면 버전 충돌로 재시도된다.
        enrollRepository.getById(enrollId).cancelFirstCome(userId);
    }

    @Recover
    public EnrollCreateResult recoverConfirm(
            ConcurrencyFailureException e, Long userId, Long boardId, EnrollCreateCommand command) {
        throw new EnrollFirstComeConflictException();
    }

    @Recover
    public void recoverCancel(ConcurrencyFailureException e, Long userId, Long enrollId) {
        throw new EnrollFirstComeConflictException();
    }
}
