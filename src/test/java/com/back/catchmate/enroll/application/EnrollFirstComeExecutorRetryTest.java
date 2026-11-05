package com.back.catchmate.enroll.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

import com.back.catchmate.board.application.BoardQueryApi;
import com.back.catchmate.board.application.dto.api.BoardInfo;
import com.back.catchmate.board.domain.exception.BoardFullException;
import com.back.catchmate.board.fixture.BoardFixture;
import com.back.catchmate.enroll.application.dto.command.EnrollCreateCommand;
import com.back.catchmate.enroll.domain.Enroll;
import com.back.catchmate.enroll.domain.EnrollRepository;
import com.back.catchmate.enroll.domain.exception.EnrollFirstComeConflictException;
import com.back.catchmate.global.config.web.RetryConfig;
import com.back.catchmate.user.application.UserQueryApi;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

// 어노테이션 값이 아니라 실제 spring-retry 프록시를 거친 동작을 확인한다 (DB·Docker 없이).
@SpringJUnitConfig({RetryConfig.class, EnrollFirstComeExecutor.class})
class EnrollFirstComeExecutorRetryTest {

    private static final EnrollCreateCommand COMMAND = new EnrollCreateCommand("같이 가요");

    @MockitoBean
    private EnrollRepository enrollRepository;

    @MockitoBean
    private UserQueryApi userQueryApi;

    @MockitoBean
    private BoardQueryApi boardQueryApi;

    @Autowired
    private EnrollFirstComeExecutor executor;

    @BeforeEach
    void openBoard() {
        given(boardQueryApi.getPublishedInfo(10L))
                .willReturn(BoardInfo.from(BoardFixture.firstCome(10L, 2L, BoardFixture.NOW)));
    }

    private static Enroll saved() {
        return Enroll.createFirstCome(1L, 10L, 2L, "같이 가요");
    }

    @Test
    @DisplayName("버전 충돌이 한 번 나면 다시 시도해 성공한다")
    void retriesOnConcurrencyFailure() {
        // given
        given(enrollRepository.saveFirstCome(any(Enroll.class)))
                .willThrow(new ObjectOptimisticLockingFailureException("Board", 10L))
                .willReturn(saved());

        // when
        assertThat(executor.confirm(1L, 10L, COMMAND)).isNotNull();

        // then
        then(enrollRepository).should(times(2)).saveFirstCome(any(Enroll.class));
    }

    @Test
    @DisplayName("데드락이 한 번 나면 다시 시도해 성공한다")
    void retriesOnDeadlock() {
        // given
        given(enrollRepository.saveFirstCome(any(Enroll.class)))
                .willThrow(new CannotAcquireLockException("deadlock"))
                .willReturn(saved());

        // when
        assertThat(executor.confirm(1L, 10L, COMMAND)).isNotNull();

        // then
        then(enrollRepository).should(times(2)).saveFirstCome(any(Enroll.class));
    }

    @Test
    @DisplayName("충돌이 3번 이어지면 재시도 안내 예외가 된다")
    void conflictAfterRetriesExhausted() {
        // given
        given(enrollRepository.saveFirstCome(any(Enroll.class)))
                .willThrow(new ObjectOptimisticLockingFailureException("Board", 10L));

        // when & then
        assertThatThrownBy(() -> executor.confirm(1L, 10L, COMMAND))
                .isExactlyInstanceOf(EnrollFirstComeConflictException.class);
        then(enrollRepository).should(times(3)).saveFirstCome(any(Enroll.class));
    }

    @Test
    @DisplayName("비즈니스 예외는 재시도하지 않고 그대로 나온다")
    void businessExceptionNotWrapped() {
        // given
        given(enrollRepository.saveFirstCome(any(Enroll.class))).willThrow(new BoardFullException());

        // when & then
        assertThatThrownBy(() -> executor.confirm(1L, 10L, COMMAND)).isExactlyInstanceOf(BoardFullException.class);
        then(enrollRepository).should(times(1)).saveFirstCome(any(Enroll.class));
    }

    @Test
    @DisplayName("취소도 충돌이 3번 이어지면 재시도 안내 예외가 된다")
    void cancelConflictAfterRetriesExhausted() {
        // given
        given(enrollRepository.getById(100L)).willThrow(new ObjectOptimisticLockingFailureException("Board", 10L));

        // when & then
        assertThatThrownBy(() -> executor.cancel(1L, 100L)).isExactlyInstanceOf(EnrollFirstComeConflictException.class);
        then(enrollRepository).should(times(3)).getById(100L);
    }
}
