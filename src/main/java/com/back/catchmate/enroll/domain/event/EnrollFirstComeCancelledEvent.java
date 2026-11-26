package com.back.catchmate.enroll.domain.event;

public record EnrollFirstComeCancelledEvent(Long enrollId, Long boardId, Long applicantId, Long boardOwnerId) {}
