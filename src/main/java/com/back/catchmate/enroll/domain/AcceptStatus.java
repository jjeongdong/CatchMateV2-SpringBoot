package com.back.catchmate.enroll.domain;

public enum AcceptStatus {
    ACCEPTED,
    PENDING,
    REJECTED,
    // 선착순 참여를 신청자가 취소한 상태. 운영 DB 컬럼이 MySQL ENUM 이라 값을 추가하면 ALTER 가 먼저 필요하다.
    CANCELLED
}
