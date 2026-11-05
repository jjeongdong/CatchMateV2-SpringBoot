package com.back.catchmate.board.application.dto.command;

import java.time.LocalDateTime;
import java.util.List;

public record BoardCreateCommand(
        String title,
        String content,
        int maxPerson,
        Long cheerClubId,
        String preferredGender,
        List<String> preferredAgeRange,
        Long gameId,
        boolean completed,
        LocalDateTime firstComeOpenAt) {}
