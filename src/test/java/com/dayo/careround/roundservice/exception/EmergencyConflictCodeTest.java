package com.dayo.careround.roundservice.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A tablet that repeats an emergency must know whether it was saved already or was never accepted. */
class EmergencyConflictCodeTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void everyConflictOfAnEmergencySaysWhichOneItIs() {
        is(handler.handleDuplicateEmergency(new DuplicateEmergencyException("done")), "done", "EMERGENCY_ALREADY_PROCESSED");
        is(handler.handleEmergencyAlreadyActive(new EmergencyAlreadyActiveException("active")), "active", "EMERGENCY_ALREADY_ACTIVE");
        is(handler.handlePatientDischarged(new PatientDischargedException("left")), "left", "PATIENT_DISCHARGED");
    }

    private static void is(ResponseEntity<Map<String, Object>> answer, String message, String code) {
        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(answer.getBody()).containsEntry("message", message).containsEntry("code", code);
    }
}
