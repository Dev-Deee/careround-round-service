package com.dayo.careround.roundservice.dto.request;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.Set;
import java.util.UUID;

// Every task is named: the server never expands "all", so nobody acknowledges a task they were not shown.
public record AcknowledgeTasksRequest(@NotEmpty Set<@NotNull UUID> taskIds) {}
