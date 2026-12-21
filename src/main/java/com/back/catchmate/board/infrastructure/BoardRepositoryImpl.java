package com.back.catchmate.board.infrastructure;

import static com.back.catchmate.board.domain.QBoard.board;

import com.back.catchmate.board.domain.Board;
import com.back.catchmate.board.domain.BoardRepository;
import com.back.catchmate.board.domain.BoardSearchCondition;
import com.back.catchmate.board.domain.exception.BoardNotFoundException;
import com.querydsl.core.Tuple;
import com.querydsl.core.types.dsl.BooleanExpression;
import com.querydsl.jpa.impl.JPAQuery;
import com.querydsl.jpa.impl.JPAQueryFactory;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class BoardRepositoryImpl implements BoardRepository {
    private final BoardJpaRepository boardJpaRepository;
    private final JPAQueryFactory jpaQueryFactory;

    @Override
    public Board save(Board newBoard) {
        return boardJpaRepository.save(newBoard);
    }

    @Override
    public int increaseCurrentPersonIfAvailable(Long boardId) {
        return boardJpaRepository.increaseCurrentPersonIfAvailable(boardId);
    }

    @Override
    public int decreaseCurrentPersonKeepingWriter(Long boardId) {
        return boardJpaRepository.decreaseCurrentPersonKeepingWriter(boardId);
    }

    @Override
    public Board getById(Long boardId) {
        return boardJpaRepository.findById(boardId).orElseThrow(BoardNotFoundException::new);
    }

    @Override
    public Board getPublishedById(Long boardId) {
        return boardJpaRepository.findByIdAndCompletedTrue(boardId).orElseThrow(BoardNotFoundException::new);
    }

    @Override
    public List<Board> findAllByIds(Collection<Long> boardIds) {
        return boardJpaRepository.findAllById(boardIds);
    }

    @Override
    public Optional<Board> findDraftByWriterId(Long writerId) {
        return boardJpaRepository.findFirstByUserIdAndCompletedFalse(writerId);
    }

    @Override
    public void deleteDraft(Board draft) {
        // draft(미완성)는 일회성·고빈도라 물리 삭제 (soft-delete 누적 방지). 의도된 예외.
        boardJpaRepository.delete(draft); // arch-audit:allow-hard-delete
    }

    @Override
    public List<Board> findAllByCondition(BoardSearchCondition condition, int limit) {
        // 조건·정렬로 ID 만 먼저 고르고 본문은 IN 으로 읽는다 (옛 조회 방식 유지).
        List<Long> boardIds = selectBoardIds(condition, limit);
        if (boardIds.isEmpty()) {
            return List.of();
        }
        return jpaQueryFactory
                .selectFrom(board)
                .where(board.id.in(boardIds))
                .orderBy(board.liftUpDate.desc(), board.id.desc())
                .fetch();
    }

    @Override
    public List<Board> findAllPublished(long offset, int limit) {
        return jpaQueryFactory
                .selectFrom(board)
                .where(board.completed.isTrue())
                .orderBy(board.createdAt.desc(), board.id.desc())
                .offset(offset)
                .limit(limit)
                .fetch();
    }

    @Override
    public long countPublished() {
        return boardJpaRepository.countByCompletedTrue();
    }

    @Override
    public List<Board> findAllByWriterId(Long writerId, long offset, int limit) {
        return jpaQueryFactory
                .selectFrom(board)
                .where(board.userId.eq(writerId))
                .orderBy(board.liftUpDate.desc(), board.id.desc())
                .offset(offset)
                .limit(limit)
                .fetch();
    }

    @Override
    public long countByWriterId(Long writerId) {
        return boardJpaRepository.countByUserId(writerId);
    }

    @Override
    public long count() {
        return boardJpaRepository.count();
    }

    private List<Long> selectBoardIds(BoardSearchCondition condition, int limit) {
        List<Long> gameIds = condition.matchingGameIds();
        if (gameIds == null || gameIds.isEmpty()) {
            return fetchPage(jpaQueryFactory.select(board.id), null, condition, limit);
        }
        // 의도적으로 경기마다 쿼리한다. 횟수는 하루 경기 수로 제한된다. game_id IN (...) 한 문장으로 합치면
        // LIMIT 때문에 옵티마이저가 정렬 인덱스를 선호해, 글이 몰린 과거 날짜에서 최신 글부터 수십만 행을 읽는다
        // (100만 건, 그 날짜 5,466건: 481,905행 477ms → 경기별 113행 8.7ms). game_id 가 등치면 인덱스 순서가
        // 곧 정렬 순서라 경기마다 limit 건에서 멈추고, 옵티마이저가 정렬 인덱스로 되돌아갈 이유도 없다.
        List<Tuple> rows = new ArrayList<>();
        for (Long gameId : gameIds) {
            rows.addAll(fetchPage(
                    jpaQueryFactory.select(board.id, board.liftUpDate), board.gameId.eq(gameId), condition, limit));
        }
        Comparator<Tuple> oldestFirst =
                Comparator.comparing((Tuple row) -> row.get(board.liftUpDate)).thenComparing(row -> row.get(board.id));
        return rows.stream()
                .sorted(oldestFirst.reversed())
                .limit(limit)
                .map(row -> row.get(board.id))
                .toList();
    }

    private <T> List<T> fetchPage(
            JPAQuery<T> selected, BooleanExpression gameFilter, BoardSearchCondition condition, int limit) {
        return selected.from(board)
                .where(
                        board.completed.isTrue(),
                        eqMaxPerson(condition.maxPerson()),
                        inPreferredTeams(condition.preferredTeamIds()),
                        gameFilter,
                        notInBlockedUsers(condition.blockedUserIds()),
                        eqWriter(condition.writerId()),
                        afterCursor(condition.lastLiftUpDate(), condition.lastBoardId()))
                .orderBy(board.liftUpDate.desc(), board.id.desc())
                .limit(limit)
                .fetch();
    }

    private BooleanExpression eqMaxPerson(Integer maxPerson) {
        return maxPerson != null ? board.maxPerson.eq(maxPerson) : null;
    }

    private BooleanExpression inPreferredTeams(List<Long> teamIds) {
        return teamIds.isEmpty() ? null : board.cheerClubId.in(teamIds);
    }

    private BooleanExpression notInBlockedUsers(List<Long> blockedUserIds) {
        return blockedUserIds.isEmpty() ? null : board.userId.notIn(blockedUserIds);
    }

    private BooleanExpression eqWriter(Long writerId) {
        return writerId != null ? board.userId.eq(writerId) : null;
    }

    private BooleanExpression afterCursor(LocalDateTime lastLiftUpDate, Long lastBoardId) {
        if (lastLiftUpDate == null || lastBoardId == null) {
            return null;
        }
        return board.liftUpDate
                .lt(lastLiftUpDate)
                .or(board.liftUpDate.eq(lastLiftUpDate).and(board.id.lt(lastBoardId)));
    }
}
