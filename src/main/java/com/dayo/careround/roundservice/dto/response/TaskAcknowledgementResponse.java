package com.dayo.careround.roundservice.dto.response;

import java.time.Instant;
import java.util.UUID;

public record TaskAcknowledgementResponse(UUID taskId, UUID acknowledgedBy, Instant acknowledgedAt) {}
