package com.dayo.careround.roundservice.data.models;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/** One care task acknowledged for a review. A task counts once: the first acknowledgement stands. */
@Getter
@Embeddable
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "careTaskId")
public class TaskAcknowledgement {
    @Column(name = "care_task_id", nullable = false)
    private UUID careTaskId;

    // Null on acknowledgements from before 11c.
    @Column(name = "acknowledged_by")
    private UUID acknowledgedBy;

    @Column(name = "acknowledged_at")
    private Instant acknowledgedAt;
}
