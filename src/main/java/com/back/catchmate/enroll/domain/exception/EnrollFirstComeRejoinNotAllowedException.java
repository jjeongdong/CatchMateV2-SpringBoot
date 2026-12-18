package com.back.catchmate.enroll.domain.exception;

import com.back.catchmate.enroll.domain.EnrollErrorCode;
import com.back.catchmate.global.error.BusinessException;

public class EnrollFirstComeRejoinNotAllowedException extends BusinessException {
    public EnrollFirstComeRejoinNotAllowedException() {
        super(EnrollErrorCode.ENROLL_FIRST_COME_REJOIN_NOT_ALLOWED);
    }
}
