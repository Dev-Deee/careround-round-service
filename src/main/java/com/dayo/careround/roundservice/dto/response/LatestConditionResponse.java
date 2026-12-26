package com.dayo.careround.roundservice.dto.response;

import java.time.Instant;
import java.util.UUID;

/** What the doctor chose when the patient was last reviewed. */
public record LatestConditionResponse(UUID patientId, String statusSummary, Instant reviewedAt, UUID doctorId) {}
