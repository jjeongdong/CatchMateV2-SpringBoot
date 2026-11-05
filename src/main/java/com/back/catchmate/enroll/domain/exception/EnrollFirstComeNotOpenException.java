package com.back.catchmate.enroll.domain.exception;

import com.back.catchmate.enroll.domain.EnrollErrorCode;
import com.back.catchmate.global.error.BusinessException;

public class EnrollFirstComeNotOpenException extends BusinessException {
    public EnrollFirstComeNotOpenException() {
        super(EnrollErrorCode.ENROLL_FIRST_COME_NOT_OPEN);
    }
}
