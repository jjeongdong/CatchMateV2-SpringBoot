package com.back.catchmate.enroll.domain.exception;

import com.back.catchmate.enroll.domain.EnrollErrorCode;
import com.back.catchmate.global.error.BusinessException;

public class EnrollFirstComeFullException extends BusinessException {
    public EnrollFirstComeFullException() {
        super(EnrollErrorCode.ENROLL_FIRST_COME_FULL);
    }
}
