package com.dayo.careround.roundservice.dto.response;

import com.dayo.careround.roundservice.data.models.enums.RoundStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record RoundResponse(
        UUID publicId,
        UUID wardId,
        RoundStatus status,
        UUID createdBy,
        UUID conductedBy,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        ReviewCounts reviewCounts,
        List<UUID> excludedPatientIds, // on create only: requested patients left out because they are discharged
        Instant scheduledFor // null for a round that was started at once
) {
    public RoundResponse withExcluded(List<UUID> excluded) {
        return new RoundResponse(publicId, wardId, status, createdBy, conductedBy, createdAt, startedAt, endedAt, reviewCounts, excluded, scheduledFor);
    }
}
