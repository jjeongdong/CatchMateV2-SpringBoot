package com.back.catchmate.board.application.event;

import com.back.catchmate.board.application.BoardCommandService;
import com.back.catchmate.enroll.domain.event.EnrollFirstComeCancelledEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class BoardEnrollFirstComeCancelledListener {
    private final BoardCommandService boardCommandService;

    // 취소와 같은 트랜잭션에서 자리를 돌려줘야 "신청은 지워졌는데 자리가 안 돌아온" 상태가 생기지 않는다.
    // 알림 INSERT(BEFORE_COMMIT)보다 먼저 게시글 행 배타 락을 잡으려고 동기로, 같은 이벤트의 채팅 리스너보다 먼저 돈다.
    // 순서가 반대면 남은 boards 외래키의 공유 락 때문에 동시 취소끼리 데드락이 난다.
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @EventListener
    public void handle(EnrollFirstComeCancelledEvent event) {
        boardCommandService.releaseFirstComeSeat(event.boardId());
    }
}
