package com.back.catchmate.chat.application.event;

import com.back.catchmate.chat.application.ChatCommandService;
import com.back.catchmate.enroll.domain.event.EnrollFirstComeCancelledEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ChatEnrollFirstComeCancelledListener {
    private final ChatCommandService chatCommandService;

    // 규칙 기본값(AFTER_COMMIT)이 아닌 동기 리스너다: 취소와 한 트랜잭션이어야 "취소됐는데 채팅방에 남은" 상태를 만들지 않는다.
    @EventListener
    public void handle(EnrollFirstComeCancelledEvent event) {
        chatCommandService.removeBoardChatRoomMember(event.boardId(), event.applicantId());
    }
}
