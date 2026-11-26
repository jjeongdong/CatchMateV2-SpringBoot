package com.back.catchmate.enroll.domain.exception;

import com.back.catchmate.enroll.domain.EnrollErrorCode;
import com.back.catchmate.global.error.BusinessException;

public class EnrollFirstComeBlockedException extends BusinessException {
    public EnrollFirstComeBlockedException() {
        super(EnrollErrorCode.ENROLL_FIRST_COME_BLOCKED);
    }
}
