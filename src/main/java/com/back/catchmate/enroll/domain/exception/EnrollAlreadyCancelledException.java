package com.back.catchmate.enroll.domain.exception;

import com.back.catchmate.enroll.domain.EnrollErrorCode;
import com.back.catchmate.global.error.BusinessException;

public class EnrollAlreadyCancelledException extends BusinessException {
    public EnrollAlreadyCancelledException() {
        super(EnrollErrorCode.ENROLL_ALREADY_CANCELLED);
    }
}
