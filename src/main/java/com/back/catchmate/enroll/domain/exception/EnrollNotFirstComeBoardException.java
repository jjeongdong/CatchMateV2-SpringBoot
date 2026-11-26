package com.back.catchmate.enroll.domain.exception;

import com.back.catchmate.enroll.domain.EnrollErrorCode;
import com.back.catchmate.global.error.BusinessException;

public class EnrollNotFirstComeBoardException extends BusinessException {
    public EnrollNotFirstComeBoardException() {
        super(EnrollErrorCode.ENROLL_NOT_FIRST_COME_BOARD);
    }
}
