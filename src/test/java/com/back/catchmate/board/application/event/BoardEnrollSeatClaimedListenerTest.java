package com.back.catchmate.board.application.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.then;

import com.back.catchmate.board.application.BoardCommandService;
import com.back.catchmate.enroll.domain.event.EnrollSeatClaimedEvent;
import java.lang.reflect.Method;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.event.TransactionalEventListener;

@ExtendWith(MockitoExtension.class)
class BoardEnrollSeatClaimedListenerTest {

    @Mock
    private BoardCommandService boardCommandService;

    @InjectMocks
    private BoardEnrollSeatClaimedListener listener;

    @Test
    @DisplayName("발행 즉시 같은 트랜잭션에서 인원을 늘린다 — 커밋 시점으로 미루면 외래키 공유 락 뒤에 UPDATE 가 와서 데드락이 난다")
    void runsSynchronously() throws Exception {
        // when
        Method handle = BoardEnrollSeatClaimedListener.class.getMethod("handle", EnrollSeatClaimedEvent.class);

        // then
        assertThat(handle.isAnnotationPresent(EventListener.class)).isTrue();
        assertThat(handle.isAnnotationPresent(TransactionalEventListener.class)).isFalse();
    }

    @Test
    @DisplayName("자리를 차지한 게시글의 인원을 늘린다")
    void increasesCurrentPerson() {
        // when
        listener.handle(new EnrollSeatClaimedEvent(10L));

        // then
        then(boardCommandService).should().increaseCurrentPerson(10L);
    }
}
