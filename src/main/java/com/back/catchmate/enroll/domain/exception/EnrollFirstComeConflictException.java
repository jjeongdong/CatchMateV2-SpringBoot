package com.back.catchmate.enroll.domain.exception;

import com.back.catchmate.enroll.domain.EnrollErrorCode;
import com.back.catchmate.global.error.BusinessException;

public class EnrollFirstComeConflictException extends BusinessException {
    public EnrollFirstComeConflictException() {
        super(EnrollErrorCode.ENROLL_FIRST_COME_CONFLICT);
    }
}
