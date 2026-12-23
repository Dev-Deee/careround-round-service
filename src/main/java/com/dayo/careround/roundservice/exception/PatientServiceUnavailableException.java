package com.dayo.careround.roundservice.exception;

public class PatientServiceUnavailableException extends RuntimeException {
    public PatientServiceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
