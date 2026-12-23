package com.dayo.careround.roundservice.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Set;
import java.util.UUID;

// Optional: without a body or without taskIds, every pending task is acknowledged. An empty list is refused, so that an
// empty selection is never taken for "all of them".
public record AcknowledgeTasksRequest(@Size(min = 1) Set<@NotNull UUID> taskIds) {}
