package com.back.catchmate.board.application.event;

import com.back.catchmate.board.application.BoardCommandService;
import com.back.catchmate.enroll.domain.event.EnrollAcceptedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class BoardEnrollAcceptedListener {
    private final BoardCommandService boardCommandService;

    // 수락과 같은 트랜잭션에서 인원을 늘려야 정원 초과 시 BoardFullException 이 수락까지 롤백한다.
    // 커밋 후 처리하면 정원을 넘겨 수락된다.
    // 인원 UPDATE 가 잡은 게시글 행 락은 커밋까지 유지되므로, 락을 쥐는 시간을 줄이려고 커밋 직전 마지막 쓰기로 둔다.
    @Order(Ordered.LOWEST_PRECEDENCE)
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void handle(EnrollAcceptedEvent event) {
        boardCommandService.increaseCurrentPerson(event.boardId());
    }
}
