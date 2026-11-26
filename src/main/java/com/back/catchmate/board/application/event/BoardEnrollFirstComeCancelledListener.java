package com.back.catchmate.board.application.event;

import com.back.catchmate.board.application.BoardCommandService;
import com.back.catchmate.enroll.domain.event.EnrollFirstComeCancelledEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class BoardEnrollFirstComeCancelledListener {
    private final BoardCommandService boardCommandService;

    // 취소와 같은 트랜잭션에서 자리를 돌려줘야 "신청은 지워졌는데 자리가 안 돌아온" 상태가 생기지 않는다.
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void handle(EnrollFirstComeCancelledEvent event) {
        boardCommandService.releaseFirstComeSeat(event.boardId());
    }
}
