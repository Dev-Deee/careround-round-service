package com.dayo.careround.roundservice.controllers;

import com.dayo.careround.roundservice.dto.response.LatestConditionResponse;
import com.dayo.careround.roundservice.services.RoundAccess;
import com.dayo.careround.roundservice.audit.PatientAccess;
import com.dayo.careround.roundservice.audit.PatientWards;
import com.dayo.careround.roundservice.dto.request.CreateRoundRequest;
import com.dayo.careround.roundservice.data.models.enums.RoundStatus;
import com.dayo.careround.roundservice.dto.response.PageResponse;
import com.dayo.careround.roundservice.dto.response.RoundPatientReviewResponse;
import com.dayo.careround.roundservice.dto.response.RoundResponse;
import com.dayo.careround.roundservice.exception.BadRequestException;
import com.dayo.careround.roundservice.grpc.ChargeVerificationClient;
import com.dayo.careround.roundservice.services.RoundPatientReviewService;
import org.springframework.security.access.AccessDeniedException;
import java.time.Instant;
import java.util.List;
import com.dayo.careround.roundservice.security.CareRoundPrincipal;
import com.dayo.careround.roundservice.services.RoundLifecycleService;
import com.dayo.careround.roundservice.services.RoundService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/rounds")
@RequiredArgsConstructor
public class RoundController {

    private static final int MAX_PATIENTS = 200;

    private final RoundService roundService;
    private final RoundLifecycleService roundLifecycleService;
    private final RoundPatientReviewService reviewService;
    private final ChargeVerificationClient chargeVerificationClient;
    private final RoundAccess roundAccess;
    private final PatientAccess access;
    private final PatientWards wards;

    private UUID open(UUID patientId) {
        access.open(patientId, wards.wardOf(patientId));
        return patientId;
    }

    @PostMapping
    @PreAuthorize("hasRole('DOCTOR') or hasRole('NURSE')")
    public ResponseEntity<RoundResponse> create(
            @Valid @RequestBody CreateRoundRequest request,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        // A doctor may always create one, so a ward without a charge nurse is never stuck.
        if (!"DOCTOR".equals(principal.role()) && !chargeVerificationClient.isActiveChargeNurse(request.wardId(), principal.userId())) {
            throw new AccessDeniedException("Only the ward's active charge nurse or a doctor can create a round");
        }
        access.openWard(request.wardId());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(roundService.create(request, principal.userId(), principal.role()));
    }

    // Paged round list, newest first (createdAt desc). doctorId = the round's conductedBy.
    // ADMIN: any filters. DOCTOR: own rounds, the SCHEDULED ones of their ward and those running there without a doctor
    // (with doctorId = themselves: own rounds only; another doctor's id -> 403).
    // NURSE: wardId required and must be the ward's active charge nurse (ward-service; 503 if unreachable).
    @GetMapping
    public ResponseEntity<PageResponse<RoundResponse>> list(
            @RequestParam(required = false) UUID wardId,
            @RequestParam(required = false) UUID doctorId,
            @RequestParam(required = false) RoundStatus status,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        UUID openInWard = null;
        switch (principal.role()) {
            case "ADMIN" -> { }
            case "DOCTOR" -> {
                if (doctorId != null && !doctorId.equals(principal.userId())) {
                    throw new AccessDeniedException("Doctors can list only their own rounds");
                }
                // Unless they ask for their own only: also what is planned in their ward, whoever planned it, and what runs there without a doctor.
                if (doctorId == null) openInWard = principal.assignedWardId();
                doctorId = principal.userId();
            }
            case "NURSE" -> {
                if (wardId == null) throw new BadRequestException("wardId is required");
                if (!chargeVerificationClient.isActiveChargeNurse(wardId, principal.userId())) {
                    throw new AccessDeniedException("Only the ward's active charge nurse can list its rounds");
                }
            }
            default -> throw new AccessDeniedException("Not allowed to list rounds");
        }
        return ResponseEntity.ok(roundService.list(wardId, doctorId, openInWard, status, from, to, page, size));
    }

    // The status word of the last review of each patient named, for a ward's list. Patients never reviewed are left out, and nobody
    // who has left the ward is sent unasked.
    @GetMapping("/latest-conditions")
    @PreAuthorize("hasRole('DOCTOR') or hasRole('NURSE') or hasRole('ADMIN')")
    public ResponseEntity<List<LatestConditionResponse>> latestConditions(@RequestParam UUID wardId, @RequestParam List<UUID> patientIds) {
        access.readWard("REVIEW", wardId);
        if (patientIds.size() > MAX_PATIENTS) throw new BadRequestException("At most " + MAX_PATIENTS + " patientIds per request");
        return ResponseEntity.ok(reviewService.latestConditions(wardId, patientIds));
    }

    // The patients on a round: one review per patient (same data as GET /api/v1/reviews?roundPublicId=).
    @GetMapping("/{publicId}/patients")
    public ResponseEntity<List<RoundPatientReviewResponse>> patients(@PathVariable UUID publicId) {
        roundAccess.read(publicId);
        return ResponseEntity.ok(reviewService.getByRoundPublicId(publicId));
    }

    @GetMapping("/{publicId}")
    public ResponseEntity<RoundResponse> getByPublicId(@PathVariable UUID publicId) {
        return ResponseEntity.ok(roundService.getByPublicId(publicId));
    }

    // PRD section 10: one task, named in the path. The same as acknowledging it on the patient's review.
    @PostMapping("/{publicId}/patients/{patientId}/tasks/{taskId}/acknowledge")
    @PreAuthorize("hasRole('DOCTOR')")
    public ResponseEntity<Void> acknowledgeTask(@PathVariable UUID publicId, @PathVariable UUID patientId, @PathVariable UUID taskId,
                                                @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(patientId);
        reviewService.acknowledgeTask(publicId, patientId, taskId, principal.userId());
        return ResponseEntity.noContent().build();
    }

    // Starts a round created with scheduledFor. Doctor, or the ward's active charge nurse.
    @PostMapping("/{publicId}/start")
    public ResponseEntity<RoundResponse> startRound(
            @PathVariable UUID publicId,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        roundAccess.open(publicId);
        return ResponseEntity.ok(roundLifecycleService.startRound(publicId, principal.userId(), principal.role()));
    }

    @PostMapping("/{publicId}/end")
    public ResponseEntity<RoundResponse> endRound(
            @PathVariable UUID publicId,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        roundAccess.open(publicId);
        return ResponseEntity.ok(roundLifecycleService.endRound(publicId, principal.userId(), principal.role()));
    }
}