package com.dayo.careround.roundservice.controllers;

import com.dayo.careround.roundservice.audit.PatientAccess;
import com.dayo.careround.roundservice.audit.PatientWards;
import com.dayo.careround.roundservice.services.RoundService;
import com.dayo.careround.roundservice.dto.request.AcknowledgeTasksRequest;
import com.dayo.careround.roundservice.dto.request.ResolveReviewRequest;
import com.dayo.careround.roundservice.dto.response.RoundPatientReviewResponse;
import com.dayo.careround.roundservice.security.CareRoundPrincipal;
import com.dayo.careround.roundservice.services.RoundPatientReviewService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/reviews")
@RequiredArgsConstructor
public class RoundPatientReviewController {

    private final RoundPatientReviewService reviewService;
    private final RoundService roundService;
    private final PatientAccess access;
    private final PatientWards wards;

    private UUID open(UUID patientId) {
        access.open(patientId, wards.wardOf(patientId));
        return patientId;
    }

    @GetMapping
    public ResponseEntity<List<RoundPatientReviewResponse>> getByRound(@RequestParam UUID roundPublicId) {
        access.readWard("REVIEW", roundService.wardOf(roundPublicId));
        return ResponseEntity.ok(reviewService.getByRoundPublicId(roundPublicId));
    }

    @PostMapping("/{reviewId}/acknowledge-tasks")
    @PreAuthorize("hasRole('DOCTOR') or hasRole('NURSE')")
    public ResponseEntity<Void> acknowledgeTasks(@PathVariable UUID reviewId,
                                                 @Valid @RequestBody AcknowledgeTasksRequest request,
                                                 @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(reviewService.patientOf(reviewId));
        reviewService.acknowledgeTasks(reviewId, request.taskIds(), principal.userId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{reviewId}/resolve")
    @PreAuthorize("hasRole('DOCTOR')") // the resolver is recorded as resolvedByDoctorId, like note commits
    public ResponseEntity<RoundPatientReviewResponse> resolve(
            @PathVariable UUID reviewId,
            @Valid @RequestBody ResolveReviewRequest request,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(reviewService.patientOf(reviewId));
        return ResponseEntity.ok(reviewService.resolve(reviewId, principal.userId(), request));
    }
}