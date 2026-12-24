package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.audit.PatientAccess;
import com.dayo.careround.patientservice.grpc.PatientExistsResponse;
import com.dayo.careround.roundservice.data.models.EmergencyEpisode;
import com.dayo.careround.roundservice.data.models.OutboxEvent;
import com.dayo.careround.roundservice.data.models.enums.OutboxStatus;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.data.repositories.OutboxEventRepository;
import com.dayo.careround.roundservice.dto.request.DeclareEmergencyRequest;
import com.dayo.careround.roundservice.dto.response.EmergencyEpisodeResponse;
import com.dayo.careround.roundservice.exception.DuplicateEmergencyException;
import com.dayo.careround.roundservice.exception.EmergencyAlreadyActiveException;
import com.dayo.careround.roundservice.exception.EmergencyEpisodeNotFoundException;
import com.dayo.careround.roundservice.exception.PatientDischargedException;
import com.dayo.careround.roundservice.exception.PatientNotFoundException;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.StatusRuntimeException;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmergencyEpisodeService {

    private final EmergencyEpisodeRepository emergencyEpisodeRepository;
    private final RoundPatientReviewService reviewService;

    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final PatientVerificationClient patientVerificationClient;
    private final PatientAccess access;

    @Transactional
    public EmergencyEpisodeResponse declare(UUID declaredBy, DeclareEmergencyRequest request) {
        UUID wardId = verifyPatientAndGetWard(request.patientId());
        access.openWithoutReason(request.patientId(), wardId);

        emergencyEpisodeRepository.lockPatient(request.patientId());
        emergencyEpisodeRepository.findByPatientIdAndResolvedAtIsNull(request.patientId())
                .ifPresent(existing -> {
                    throw new EmergencyAlreadyActiveException(
                            "This patient already has an active, unresolved emergency episode");
                });

        if (emergencyEpisodeRepository.existsByIdempotencyKey(request.idempotencyKey())) {
            throw new DuplicateEmergencyException("This emergency declaration was already processed");
        }

        EmergencyEpisode episode = new EmergencyEpisode();
        episode.setPatientId(request.patientId());
        episode.setDeclaredBy(declaredBy);
        episode.setWardId(wardId);
        episode.setIdempotencyKey(request.idempotencyKey());

        // saveAndFlush so a concurrent duplicate's unique-key violation surfaces here, not at commit
        try {
            emergencyEpisodeRepository.saveAndFlush(episode);
        } catch (DataIntegrityViolationException e) {
            throw new DuplicateEmergencyException("This emergency declaration was already processed");
        }

        access.wrote("DECLARE", "EMERGENCY", episode.getId(), episode.getPatientId());
        publishEmergencyDeclared(episode);

        reviewService.suspendForEmergency(request.patientId());

        return toResponse(episode);
    }

    @Transactional
    public EmergencyEpisodeResponse resolve(UUID episodeId, UUID resolvedBy) {
        UUID patientId = emergencyEpisodeRepository.findPatientIdById(episodeId)
                .orElseThrow(() -> new EmergencyEpisodeNotFoundException("No emergency episode with that id"));
        emergencyEpisodeRepository.lockPatient(patientId);
        // Everyone locks reviews first and writes the episode after them; a round being ended is waited for here.
        reviewService.lockOpenReviews(patientId);
        EmergencyEpisode episode = emergencyEpisodeRepository.findById(episodeId)
                .orElseThrow(() -> new EmergencyEpisodeNotFoundException("No emergency episode with that id"));

        access.openWithoutReason(patientId, episode.getWardId());
        if (episode.getResolvedAt() != null) {
            access.read("EMERGENCY", episodeId, patientId);
            return toResponse(episode); // already resolved — idempotent no-op, not an error
        }

        episode.setResolvedAt(Instant.now());
        episode.setResolvedBy(resolvedBy);
        // Flushed before the suspended reviews are read, in a statement that sees what others committed meanwhile.
        emergencyEpisodeRepository.saveAndFlush(episode);

        access.wrote("STABILIZE", "EMERGENCY", episode.getId(), patientId);
        publishEmergencyResolved(episode);

        reviewService.reopenAfterStabilization(episode.getPatientId());

        return toResponse(episode);
    }

    public EmergencyEpisodeResponse getActiveForPatient(UUID patientId) {
        EmergencyEpisode episode = emergencyEpisodeRepository
                .findByPatientIdAndResolvedAtIsNull(patientId)
                .orElseThrow(() -> new EmergencyEpisodeNotFoundException("No active emergency for this patient"));
        access.openWithoutReason(patientId, episode.getWardId());
        access.read("EMERGENCY", episode.getId(), patientId);
        return toResponse(episode);
    }

    private void publishEmergencyDeclared(EmergencyEpisode episode) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("patientId", episode.getPatientId().toString());
            payload.put("wardId", episode.getWardId() != null ? episode.getWardId().toString() : null);
            payload.put("declaredBy", episode.getDeclaredBy().toString());
            payload.put("declaredAt", episode.getDeclaredAt().toString());
            payload.put("occurredAt", episode.getDeclaredAt().toString());

            OutboxEvent event = new OutboxEvent();
            event.setIdempotencyKey("emergency-declared-" + episode.getId());
            event.setEventType(EmergencyEventPublisher.TOPIC);
            event.setStatus(OutboxStatus.PENDING);
            event.setPayload(objectMapper.writeValueAsString(payload));
            event.setAttempts(0);
            event.setNextRetryAt(Instant.now());
            outboxEventRepository.save(event);
        } catch (Exception e) {
            // Not swallowed: the declaration rolls back, so nobody believes the ward was told.
            throw new IllegalStateException("The emergency could not be announced", e);
        }
    }

    // Same transaction as the resolve, so the event exists if and only if the resolve committed.
    // wardId is the one captured at declare time (may be null if the ward was unknown then).
    private void publishEmergencyResolved(EmergencyEpisode episode) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("patientId", episode.getPatientId().toString());
            payload.put("wardId", episode.getWardId() != null ? episode.getWardId().toString() : null);
            payload.put("resolvedBy", episode.getResolvedBy().toString());
            payload.put("resolvedAt", episode.getResolvedAt().toString());
            payload.put("occurredAt", episode.getResolvedAt().toString());

            OutboxEvent event = new OutboxEvent();
            event.setIdempotencyKey("emergency-resolved-" + episode.getId());
            event.setEventType("PATIENT_EMERGENCY_RESOLVED");
            event.setStatus(OutboxStatus.PENDING);
            event.setPayload(objectMapper.writeValueAsString(payload));
            event.setAttempts(0);
            event.setNextRetryAt(Instant.now());
            outboxEventRepository.save(event);
        } catch (Exception e) {
            log.error("Failed to build PATIENT_EMERGENCY_RESOLVED outbox event: {}", e.getMessage(), e);
        }
    }

    private EmergencyEpisodeResponse toResponse(EmergencyEpisode episode) {
        return new EmergencyEpisodeResponse(
                episode.getId(), episode.getPatientId(), episode.getDeclaredBy(),
                episode.getDeclaredAt(), episode.getResolvedAt()
        );
    }

    // A confirmed unknown patient is rejected. If patient-service cannot answer, the emergency is still
    // accepted: declaring an emergency must not depend on a lookup service being up. The ward is then
    // unknown (null) and the event carries wardId=null for notification-service to resolve.
    private UUID verifyPatientAndGetWard(UUID patientId) {
        PatientExistsResponse reply;
        try {
            reply = patientVerificationClient.lookup(patientId);
        } catch (StatusRuntimeException e) {
            log.warn("Emergency for patient {} accepted WITHOUT the discharge check: patient-service did not answer ({}); wardId unknown",
                    patientId, e.getStatus().getCode());
            return null;
        }
        if (!reply.getExists()) {
            throw new PatientNotFoundException("No patient with id " + patientId + " exists");
        }
        if (PatientVerificationClient.isDischarged(reply)) {
            throw new PatientDischargedException("This patient has been discharged: a new emergency cannot be declared");
        }
        if (reply.getWardId().isEmpty()) {
            log.warn("patient-service returned no ward for patient {} — wardId unknown", patientId);
            return null;
        }
        return UUID.fromString(reply.getWardId());
    }
}
