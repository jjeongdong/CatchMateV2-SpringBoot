package com.back.catchmate.board.infrastructure;

import com.back.catchmate.board.domain.Board;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BoardJpaRepository extends JpaRepository<Board, Long> {
    // 정원 규칙을 엔티티가 아니라 쿼리에 둔 예외다. 읽고 쓰는 사이의 충돌과 재시도를 없애려고 확인과 증가를 한 문장으로 한다.
    // 측정 근거: docs/first-come-redesign-bench.md. 버전을 함께 올려 먼저 읽어 둔 글 수정의 @Version 검사가 계속 동작하게 한다.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
            """
            UPDATE Board b SET b.currentPerson = b.currentPerson + 1, b.version = b.version + 1
            WHERE b.id = :boardId AND b.deletedAt IS NULL AND b.currentPerson < b.maxPerson
            """)
    int increaseCurrentPersonIfAvailable(@Param("boardId") Long boardId);

    // 1 은 Board.WRITER_ONLY 와 같은 값이다. 작성자 자리는 돌려주지 않는다.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
            """
            UPDATE Board b SET b.currentPerson = b.currentPerson - 1, b.version = b.version + 1
            WHERE b.id = :boardId AND b.deletedAt IS NULL AND b.currentPerson > 1
            """)
    int decreaseCurrentPersonKeepingWriter(@Param("boardId") Long boardId);

    Optional<Board> findByIdAndCompletedTrue(Long boardId);

    Optional<Board> findFirstByUserIdAndCompletedFalse(Long userId);

    long countByCompletedTrue();

    long countByUserId(Long userId);
}
