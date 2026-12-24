package com.dayo.careround.roundservice.data.models;

import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Data
@Entity
@Table(name = "round_patient_reviews")
public class RoundPatientReview {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private UUID roundId;

    @Column(nullable = false)
    private UUID patientId;

    // The ward the patient lay on when the review was made: a round may take in patients of other wards. Null before 11b.
    @Column
    private UUID patientWardId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private RoundPatientReviewState state = RoundPatientReviewState.PENDING;

    @Column(nullable = false)
    private boolean tasksAcknowledged = false;

    // Care-task public ids that were pending when tasks were last acknowledged (FR-1.3a).
    // Resolve is blocked while any currently pending task is missing from this set.
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "round_patient_review_acknowledged_tasks", joinColumns = @JoinColumn(name = "review_id"),
            uniqueConstraints = @UniqueConstraint(name = "uk_review_acknowledged_task", columnNames = {"review_id", "care_task_id"}))
    private Set<TaskAcknowledgement> taskAcknowledgements = new HashSet<>();

    public Set<UUID> acknowledgedTaskIds() {
        return taskAcknowledgements.stream().map(TaskAcknowledgement::getCareTaskId).collect(java.util.stream.Collectors.toSet());
    }

    @Column
    private UUID clinicalNoteId;

    @Column
    private String statusSummary; // e.g. "Improving" | "Stable" | "Needs attention" | "Critical"

    @Column
    private UUID resolvedByDoctorId;

    @Column
    private Instant reviewedAt;
}