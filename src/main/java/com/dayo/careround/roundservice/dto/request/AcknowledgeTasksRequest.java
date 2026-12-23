package com.dayo.careround.roundservice.dto.request;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.Set;
import java.util.UUID;

// Optional body: without one, every pending task is acknowledged. A body must name tasks, so that an empty selection or a
// misspelled field is never taken for "all of them".
public record AcknowledgeTasksRequest(@NotEmpty Set<@NotNull UUID> taskIds) {}
