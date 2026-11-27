package com.back.catchmate.board.application.event;

import com.back.catchmate.board.application.BoardCommandService;
import com.back.catchmate.enroll.domain.event.EnrollSeatClaimedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class BoardEnrollSeatClaimedListener {
    private final BoardCommandService boardCommandService;

    // 규칙 기본값(AFTER_COMMIT)이 아닌 동기 리스너다. 같은 트랜잭션이어야 정원 초과 시 BoardFullException 이 수락까지 롤백한다.
    // 발행 즉시 실행해 게시글 행 배타 락을 트랜잭션의 첫 쓰기로 잡는다. 운영 DB 에 남은 boards 외래키가 있으면 신청·알림
    // INSERT 가 게시글 행에 공유 락을 먼저 잡아, 뒤이은 UPDATE 끼리 서로를 기다리는 데드락이 난다.
    @EventListener
    public void handle(EnrollSeatClaimedEvent event) {
        boardCommandService.increaseCurrentPerson(event.boardId());
    }
}
