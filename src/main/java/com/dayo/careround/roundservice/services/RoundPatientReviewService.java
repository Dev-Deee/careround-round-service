package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.dto.response.LatestConditionResponse;
import com.dayo.careround.roundservice.audit.PatientAccess;
import com.dayo.careround.roundservice.data.models.TaskAcknowledgement;
import com.dayo.careround.roundservice.dto.response.TaskAcknowledgementResponse;
import com.dayo.careround.roundservice.exception.PatientServiceUnavailableException;
import com.dayo.careround.patientservice.grpc.PatientExistsResponse;
import org.springframework.transaction.support.TransactionTemplate;
import com.dayo.careround.roundservice.data.models.EmergencyEpisode;
import com.dayo.careround.roundservice.data.models.OutboxEvent;
import com.dayo.careround.roundservice.data.models.Round;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.OutboxStatus;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import com.dayo.careround.roundservice.data.models.enums.RoundStatus;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.data.repositories.OutboxEventRepository;
import com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import com.dayo.careround.roundservice.dto.request.ResolveReviewRequest;
import com.dayo.careround.roundservice.dto.response.RoundPatientReviewResponse;
import com.dayo.careround.roundservice.exception.ReviewNotFoundException;
import com.dayo.careround.roundservice.exception.ReviewNotResolvableException;
import com.dayo.careround.roundservice.exception.RoundNotFoundException;
import com.dayo.careround.roundservice.grpc.CareTaskQueryClient;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import io.grpc.StatusRuntimeException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.transaction.Transactional;
import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import com.dayo.careround.roundservice.exception.NoteReviewMismatchException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class RoundPatientReviewService {

    private final RoundPatientReviewRepository reviewRepository;
    private final EmergencyEpisodeRepository emergencyEpisodeRepository;
    private final RoundService roundService;
    private final RoundRepository roundRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final CareTaskQueryClient careTaskQueryClient;
    private final PatientVerificationClient patientVerificationClient;
    private final TransactionTemplate transactionTemplate;
    private final PatientAccess access;
    public List<RoundPatientReviewResponse> getByRoundPublicId(UUID roundPublicId) {
        Round round = roundRepository.findByPublicId(roundPublicId)
                .orElseThrow(() -> new RoundNotFoundException("No round with that public id"));
        return getByRound(round.getId());
    }


    public List<RoundPatientReviewResponse> getByRound(UUID roundId) {
        return reviewRepository.findByRoundId(roundId).stream()
                .map(this::toResponse)
                .toList();
    }

    /**
     * Acknowledges the named care tasks. Each must be pending for the patient, or acknowledged on this review already: a
     * repeat changes nothing and keeps the first person and time. The review is locked and read only after care-task-service
     * has answered, so a discharge that closed it meanwhile is seen and never undone.
     */
    public void acknowledgeTasks(UUID reviewId, Set<UUID> taskIds, UUID staffId) {
        UUID patientId = reviewRepository.findPatientIdById(reviewId)
                .orElseThrow(() -> new ReviewNotFoundException("No review with that id"));
        Set<UUID> pending = new HashSet<>(careTaskQueryClient.getPendingTaskIds(patientId));

        transactionTemplate.executeWithoutResult(tx -> {
            RoundPatientReview review = lockOrThrow(reviewId);
            if (review.getState() != RoundPatientReviewState.PENDING && review.getState() != RoundPatientReviewState.SUSPENDED) {
                throw new ReviewNotResolvableException("Only an open review can be acknowledged — current state: " + review.getState());
            }
            requireStarted(review);
            Set<UUID> fresh = new HashSet<>(taskIds);
            fresh.removeAll(review.acknowledgedTaskIds());
            if (!pending.containsAll(fresh)) {
                fresh.removeAll(pending);
                throw new ReviewNotResolvableException("Not pending for this patient, reload the tasks: " + fresh);
            }
            Instant now = Instant.now();
            fresh.forEach(id -> review.getTaskAcknowledgements().add(new TaskAcknowledgement(id, staffId, now)));
            review.setTasksAcknowledged(review.acknowledgedTaskIds().containsAll(pending));
            reviewRepository.save(review);
            fresh.forEach(id -> access.wrote("ACKNOWLEDGE", "CARE_TASK", id, patientId));
            reviewRepository.flush(); // the review is written before the round, as everywhere
            takeRound(review.getRoundId(), staffId);
        });
    }

    public void acknowledgeTask(UUID roundPublicId, UUID patientId, UUID taskId, UUID staffId) {
        Round round = roundRepository.findByPublicId(roundPublicId)
                .orElseThrow(() -> new RoundNotFoundException("No round with that public id"));
        RoundPatientReview review = reviewRepository.findByRoundIdAndPatientId(round.getId(), patientId).stream()
                .min(java.util.Comparator.comparing(r -> r.getState() != RoundPatientReviewState.PENDING && r.getState() != RoundPatientReviewState.SUSPENDED))
                .orElseThrow(() -> new ReviewNotFoundException("This patient is not on that round"));
        acknowledgeTasks(review.getId(), Set.of(taskId), staffId);
    }

    // Called when a note is committed with ?reviewId: the note must be this review's patient's ROUND note, and the
    // review must still be open. A note for patient A can no longer satisfy patient B's review.
    // A review closed by a discharge is left alone and the note is still committed: a draft begun before the discharge
    // must not be lost. Runs in the commit's transaction, which holds the review's row lock until it ends.
    @Transactional
    public void attachNote(UUID reviewId, Note note) {
        RoundPatientReview review = lockOrThrow(reviewId);
        if (!review.getPatientId().equals(note.getPatientId())) {
            throw new NoteReviewMismatchException("This note is for a different patient than the review");
        }
        if (note.getContext() != NoteContext.ROUND) {
            throw new NoteReviewMismatchException("Only a ROUND note can satisfy a round review (this note is " + note.getContext() + ")");
        }
        if (review.getState() == RoundPatientReviewState.DISCHARGED) {
            log.info("Note {} committed; review {} was closed by a discharge and is unchanged", note.getId(), reviewId);
            return;
        }
        if (review.getState() != RoundPatientReviewState.PENDING && review.getState() != RoundPatientReviewState.SUSPENDED) {
            throw new NoteReviewMismatchException("This review is already " + review.getState());
        }
        requireStarted(review);
        review.setClinicalNoteId(note.getId());
        reviewRepository.save(review);
        wrote("ATTACH_NOTE", review);
        reviewRepository.flush();
        takeRound(review.getRoundId(), note.getAuthorId());
    }

    /**
     * Three-gate completion: every pending care task acknowledged (FR-1.3a) + clinical note committed
     * + status summary set.
     * Note commitment itself is verified by the caller (NoteService) before this is invoked —
     * this method assumes clinicalNoteId already points to a COMMITTED note.
     * The review is locked and read only after care-task-service has answered: a discharge that closed it meanwhile
     * wins (409, no PATIENT_REVIEW_COMPLETED). No transaction, and so no database connection, is open during the calls.
     */
    public RoundPatientReviewResponse resolve(UUID reviewId, UUID doctorId, ResolveReviewRequest request) {
        UUID patientId = reviewRepository.findPatientIdById(reviewId)
                .orElseThrow(() -> new ReviewNotFoundException("No review with that id"));
        Set<UUID> unacknowledged = new HashSet<>(careTaskQueryClient.getPendingTaskIds(patientId));
        requireNotDischarged(patientId); // the last call before the lock, so its answer is as fresh as it can be
        return transactionTemplate.execute(tx -> resolveLocked(reviewId, doctorId, request, unacknowledged));
    }

    private RoundPatientReviewResponse resolveLocked(UUID reviewId, UUID doctorId, ResolveReviewRequest request, Set<UUID> unacknowledged) {
        RoundPatientReview review = lockOrThrow(reviewId);
        if (review.getState() != RoundPatientReviewState.PENDING) {
            throw new ReviewNotResolvableException(
                    "Only a PENDING review can be resolved — current state: " + review.getState());
        }
        requireStarted(review);
        unacknowledged.removeAll(review.acknowledgedTaskIds()); // the live pending set decides: nothing pending, nothing to acknowledge
        if (!unacknowledged.isEmpty()) {
            throw new ReviewNotResolvableException(unacknowledged.size()
                    + " pending care task(s) not acknowledged: " + unacknowledged);
        }
        if (review.getClinicalNoteId() == null) {
            throw new ReviewNotResolvableException("A committed clinical note is required before resolving");
        }

        review.setTasksAcknowledged(true);
        review.setState(RoundPatientReviewState.RESOLVED);
        review.setStatusSummary(request.statusSummary());
        review.setResolvedByDoctorId(doctorId);
        review.setReviewedAt(Instant.now());
        // Written now, before the round is locked: a discharge locks the review and then the round, so the opposite
        // order here could deadlock with it.
        reviewRepository.saveAndFlush(review);
        wrote("RESOLVE", review);
        takeRound(review.getRoundId(), doctorId);

        publishReviewCompleted(review);

        roundService.recheckCompletion(review.getRoundId());
        return toResponse(review);
    }

    /**
     * Called when a patient's EmergencyEpisode is declared. A review that a discharge closed stays closed.
     */
    @Transactional
    public void suspendForEmergency(UUID patientId) {
        reviewRepository.lockByPatientIdAndState(patientId, RoundPatientReviewState.PENDING).stream()
                .filter(this::isInActiveRound)
                .forEach(review -> {
                    review.setState(RoundPatientReviewState.SUSPENDED);
                    reviewRepository.save(review);
                    wrote("SUSPEND", review);
                });
    }

    // Before an episode is resolved: waits for whoever is starting, ending or resolving a review of the patient.
    @Transactional
    public void lockOpenReviews(UUID patientId) {
        reviewRepository.lockOpenByPatientId(patientId, List.of(RoundPatientReviewState.PENDING, RoundPatientReviewState.SUSPENDED));
    }

    /**
     * Called when a scheduled round starts, with its reviews locked: emergencies declared before the start did not touch
     * them (suspendForEmergency skips a round that is not in progress).
     */
    @Transactional
    public void suspendActiveEmergencies(List<RoundPatientReview> lockedReviews) {
        List<RoundPatientReview> pending = lockedReviews.stream().filter(r -> r.getState() == RoundPatientReviewState.PENDING).toList();
        if (pending.isEmpty()) return;
        Set<UUID> inEmergency = emergencyEpisodeRepository
                .lockActiveByPatientIds(pending.stream().map(RoundPatientReview::getPatientId).toList()).stream()
                .map(EmergencyEpisode::getPatientId).collect(java.util.stream.Collectors.toSet());
        pending.stream().filter(r -> inEmergency.contains(r.getPatientId())).forEach(r -> {
            r.setState(RoundPatientReviewState.SUSPENDED);
            reviewRepository.save(r);
            wrote("SUSPEND", r);
        });
    }

    /**
     * Called when an EmergencyEpisode resolves — reopens the review in the SAME round.
     */
    @Transactional
    public void reopenAfterStabilization(UUID patientId) {
        reviewRepository.lockByPatientIdAndState(patientId, RoundPatientReviewState.SUSPENDED).stream()
                .filter(this::isInActiveRound)
                .forEach(review -> {
                    review.setState(RoundPatientReviewState.PENDING);
                    reviewRepository.save(review);
                    wrote("REOPEN", review);
                });
    }

    /**
     * Called for PATIENT_DISCHARGED: every open review of the patient (PENDING or SUSPENDED, in any round, also one
     * already ended) becomes DISCHARGED, and each affected round re-derives COMPLETED. Publishes nothing: a discharge is not
     * a review completion and must not notify family. Returns how many reviews it closed; a redelivery closes none.
     */
    @Transactional
    public int closeForDischarge(UUID patientId) {
        List<RoundPatientReview> open = reviewRepository.lockOpenByPatientId(patientId,
                List.of(RoundPatientReviewState.PENDING, RoundPatientReviewState.SUSPENDED));
        Set<UUID> rounds = new java.util.TreeSet<>();
        for (RoundPatientReview review : open) {
            review.setState(RoundPatientReviewState.DISCHARGED);
            reviewRepository.saveAndFlush(review);
            wrote("CLOSE_DISCHARGED", review);
            rounds.add(review.getRoundId());
        }
        for (UUID roundId : rounds) {
            // A review whose round row is missing must not stop the patient's other reviews from closing.
            if (roundRepository.existsById(roundId)) roundService.recheckCompletion(roundId);
            else log.error("Review(s) of patient {} closed, but their round {} does not exist", patientId, roundId);
        }
        return open.size();
    }

    /**
     * Called when a round ends while a review is still SUSPENDED — carries it forward
     * to a fresh review in the next round, per the locked state machine. The caller completes the old round itself, after
     * every review is written (reviews before the round, the same lock order as a discharge).
     */
    @Transactional
    public void carryForward(UUID reviewId, UUID newRoundId) {
        RoundPatientReview review = lockOrThrow(reviewId);

        if (review.getState() != RoundPatientReviewState.SUSPENDED) {
            throw new ReviewNotResolvableException(
                    "Only a SUSPENDED review can be carried forward — current state: " + review.getState());
        }

        review.setState(RoundPatientReviewState.CARRIED_FORWARD);
        reviewRepository.saveAndFlush(review);
        wrote("CARRY_FORWARD", review);

        RoundPatientReview freshReview = new RoundPatientReview();
        freshReview.setRoundId(newRoundId);
        freshReview.setPatientId(review.getPatientId());
        freshReview.setPatientWardId(review.getPatientWardId());
        // Still in the emergency that suspended it: suspended in the new round too. Stabilizing waits for this review's lock.
        freshReview.setState(emergencyEpisodeRepository.existsByPatientIdAndResolvedAtIsNull(review.getPatientId())
                ? RoundPatientReviewState.SUSPENDED : RoundPatientReviewState.PENDING);
        reviewRepository.save(freshReview);
        wrote("CREATE", freshReview);
    }

    // The discharge event takes a few seconds to close the review; until then patient-service already knows. Without its
    // answer the review is not resolved (503): the family could be told about a review of a patient who has left.
    private void requireNotDischarged(UUID patientId) {
        PatientExistsResponse patient;
        try {
            patient = patientVerificationClient.lookup(patientId);
        } catch (StatusRuntimeException e) {
            throw new PatientServiceUnavailableException("Could not check whether the patient has been discharged (patient-service: "
                    + e.getStatus().getCode() + ")", e);
        }
        if (PatientVerificationClient.isDischarged(patient)) {
            throw new ReviewNotResolvableException("The patient has been discharged: this review can no longer be resolved");
        }
    }

    // The reviews of a SCHEDULED round exist already, but the work on them begins with the round, and never
    // does if the round is cancelled first.
    private void requireStarted(RoundPatientReview review) {
        if (roundRepository.neverStarted(review.getRoundId())) {
            throw new ReviewNotResolvableException("This round was not started");
        }
    }

    private void wrote(String action, RoundPatientReview review) {
        access.wrote(action, "REVIEW", review.getId(), review.getPatientId());
    }

    // Whose review it is, before it is opened. 404 for an unknown one.
    public UUID patientOf(UUID reviewId) {
        return reviewRepository.findPatientIdById(reviewId)
                .orElseThrow(() -> new ReviewNotFoundException("No review with that id"));
    }

    private RoundPatientReview lockOrThrow(UUID reviewId) {
        return reviewRepository.findForUpdateById(reviewId)
                .orElseThrow(() -> new ReviewNotFoundException("No review with that id"));
    }

    // A round no doctor has yet goes to the first one who works on a review of it. Called with the review locked, the
    // usual order. Locked at its first load: the whole row is written back, so a stale copy would undo a round just ended.
    private void takeRound(UUID roundId, UUID doctorId) {
        roundRepository.findForUpdateById(roundId)
                .filter(round -> round.getConductedBy() == null)
                .ifPresent(round -> { round.setConductedBy(doctorId); roundRepository.save(round); });
    }

    private void publishReviewCompleted(RoundPatientReview review) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("patientId", review.getPatientId().toString());
            payload.put("roundId", review.getRoundId().toString());
            payload.put("statusSummary", review.getStatusSummary());
            payload.put("resolvedByDoctorId", review.getResolvedByDoctorId().toString());
            Round round = roundRepository.findById(review.getRoundId()).orElse(null);
            payload.put("wardId", round != null ? round.getWardId().toString() : null);
            payload.put("roundPublicId", round != null ? round.getPublicId().toString() : null);
            payload.put("occurredAt", (review.getReviewedAt() != null ? review.getReviewedAt() : Instant.now()).toString());

            OutboxEvent event = new OutboxEvent();
            event.setIdempotencyKey("review-completed-" + review.getId());
            event.setEventType("PATIENT_REVIEW_COMPLETED");
            event.setStatus(OutboxStatus.PENDING);
            event.setPayload(objectMapper.writeValueAsString(payload));
            event.setAttempts(0);
            event.setNextRetryAt(Instant.now());
            outboxEventRepository.save(event);
        } catch (Exception e) {
            log.error("Failed to build PATIENT_REVIEW_COMPLETED outbox event: {}", e.getMessage(), e);
        }
    }

    private RoundPatientReviewResponse toResponse(RoundPatientReview review) {
        return new RoundPatientReviewResponse(
                review.getId(), review.getRoundId(), review.getPatientId(),
                review.getState(), review.isTasksAcknowledged(), review.getClinicalNoteId(),
                review.getStatusSummary(), review.getResolvedByDoctorId(), review.getReviewedAt(),
                roundRepository.findById(review.getRoundId()).map(Round::getPublicId).orElse(null),
                review.getTaskAcknowledgements().stream().map(a -> new TaskAcknowledgementResponse(a.getCareTaskId(),
                        a.getAcknowledgedBy(), a.getAcknowledgedAt())).toList()
        );
    }

    private boolean isInActiveRound(RoundPatientReview review) {
        return roundRepository.findById(review.getRoundId())
                .map(round -> round.getStatus() == RoundStatus.IN_PROGRESS)
                .orElse(false);
    }

    public List<LatestConditionResponse> latestConditions(UUID wardId, Collection<UUID> patients) {
        return patients.isEmpty() ? List.of() : reviewRepository.findLatestConditions(wardId, patients);
    }
}
