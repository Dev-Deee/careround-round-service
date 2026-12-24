package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.audit.PatientAccess;
import org.springframework.transaction.support.TransactionTemplate;
import com.dayo.careround.roundservice.exception.RoundNotStartableException;
import com.dayo.careround.roundservice.data.models.Round;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import com.dayo.careround.roundservice.data.models.enums.RoundStatus;
import com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import com.dayo.careround.roundservice.dto.response.RoundResponse;
import com.dayo.careround.roundservice.exception.NotAuthorizedToEndRoundException;
import com.dayo.careround.roundservice.exception.RoundNotFoundException;
import com.dayo.careround.roundservice.grpc.ChargeVerificationClient;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class RoundLifecycleService {

    private static final List<RoundPatientReviewState> OPEN = List.of(RoundPatientReviewState.PENDING, RoundPatientReviewState.SUSPENDED);

    private final RoundRepository roundRepository;
    private final RoundPatientReviewRepository reviewRepository;
    private final RoundPatientReviewService reviewService;
    private final ChargeVerificationClient chargeVerificationClient;
    private final RoundService roundService;
    private final TransactionTemplate transactionTemplate;
    private final PatientVerificationClient patientVerificationClient;
    private final PatientAccess access;

    // No new lookup begins after this; one takes 5 s at most, so a start stays well within the gateway's 30 s.
    java.time.Duration dischargeCheckTime = java.time.Duration.ofSeconds(5);

    /**
     * Starts a SCHEDULED round: a doctor, or the ward's active charge nurse. Starting it again changes nothing. A patient
     * with an active emergency is SUSPENDED, as if the emergency had been declared during the round. One who was discharged
     * without this round hearing of it (while it was being created, or a discharge event given up on) is closed.
     */
    public RoundResponse startRound(UUID roundPublicId, UUID callerUserId, String callerRole) {
        RoundRepository.RoundKey key = roundRepository.findKeyByPublicId(roundPublicId)
                .orElseThrow(() -> new RoundNotFoundException("No round with that public id"));
        requireDoctorOrChargeNurse(key.getWardId(), callerUserId, callerRole, "start"); // may ask ward-service: no transaction yet
        Set<UUID> discharged = dischargedPatients(key.getId()); // asks patient-service: no transaction yet
        return transactionTemplate.execute(tx -> startLocked(key, callerUserId, callerRole, discharged));
    }

    // Patients nobody could be asked about in time stay on the round: resolving asks patient-service again.
    private Set<UUID> dischargedPatients(UUID roundId) {
        Set<UUID> discharged = new HashSet<>();
        if (!roundRepository.neverStarted(roundId)) return discharged; // a repeated start changes nothing
        long begin = System.nanoTime();
        int unanswered = 0;
        for (UUID patientId : reviewRepository.findPatientIdsByRoundIdAndStateIn(roundId, OPEN)) {
            if (System.nanoTime() - begin >= dischargeCheckTime.toNanos()) {
                unanswered++;
                continue;
            }
            try {
                if (PatientVerificationClient.isDischarged(patientVerificationClient.lookup(patientId))) discharged.add(patientId);
            } catch (io.grpc.StatusRuntimeException e) {
                unanswered++;
            }
        }
        if (unanswered > 0) {
            log.warn("Round {} started WITHOUT the discharge check for {} patient(s): patient-service did not answer in time", roundId, unanswered);
        }
        return discharged;
    }

    private RoundResponse startLocked(RoundRepository.RoundKey key, UUID callerUserId, String callerRole, Set<UUID> discharged) {
        // Same lock order as everywhere: the reviews, then the round.
        List<RoundPatientReview> reviews = reviewRepository.lockByRoundId(key.getId());
        Round round = roundRepository.findForUpdateById(key.getId())
                .orElseThrow(() -> new RoundNotFoundException("No round with that public id"));
        if (round.getStatus() == RoundStatus.IN_PROGRESS) {
            return roundService.toResponse(round);
        }
        if (round.getStatus() == RoundStatus.COMPLETED) {
            throw new RoundNotStartableException("This round is already completed");
        }
        openPatients(reviews, key.getWardId());
        List<RoundPatientReview> left = reviews.stream()
                .filter(r -> OPEN.contains(r.getState()) && discharged.contains(r.getPatientId())).toList();
        left.forEach(r -> r.setState(RoundPatientReviewState.DISCHARGED));
        reviewRepository.saveAll(left);
        left.forEach(r -> access.wrote("CLOSE_DISCHARGED", "REVIEW", r.getId(), r.getPatientId()));
        reviewService.suspendActiveEmergencies(reviews);
        round.setStatus(RoundStatus.IN_PROGRESS);
        round.setStartedAt(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)); // as stored: a repeated start answers the same
        if (round.getConductedBy() == null && "DOCTOR".equals(callerRole)) {
            round.setConductedBy(callerUserId);
        }
        roundRepository.save(round);
        access.wroteWard("START", "ROUND", round.getPublicId(), round.getWardId());
        if (!left.isEmpty()) roundService.recheckCompletion(round.getId()); // nobody may be left to review
        return roundService.toResponse(round);
    }

    // The caller opened the round's ward, with a reason if it is not theirs: that covers the patients on the round.
    private void openPatients(List<RoundPatientReview> reviews, UUID wardId) {
        reviews.forEach(r -> access.openWithoutReason(r.getPatientId(), wardId));
    }

    private void requireDoctorOrChargeNurse(UUID wardId, UUID callerUserId, String callerRole, String action) {
        boolean authorized = "DOCTOR".equals(callerRole)
                || ("NURSE".equals(callerRole) && chargeVerificationClient.isActiveChargeNurse(wardId, callerUserId));
        if (!authorized) {
            throw new NotAuthorizedToEndRoundException("Only a doctor or the active charge nurse for this ward may " + action + " a round");
        }
    }

    /**
     * Explicitly ends a round. Ending one that never started cancels it. Any SUSPENDED review is carried forward into a
     * fresh round (same ward); the current round is marked COMPLETED regardless
     * of whether every review reached a terminal state naturally.
     */
    @Transactional
    public RoundResponse endRound(UUID roundPublicId, UUID callerUserId, String callerRole) {
        RoundRepository.RoundKey key = roundRepository.findKeyByPublicId(roundPublicId)
                .orElseThrow(() -> new RoundNotFoundException("No round with that public id"));

        requireDoctorOrChargeNurse(key.getWardId(), callerUserId, callerRole, "end");

        // Locked after ward-service has answered: every review first, then the round. Both are read fresh here, so a
        // review closed by a discharge is not carried forward and a round already ended is not ended twice.
        List<RoundPatientReview> reviews = reviewRepository.lockByRoundId(key.getId());
        Round round = roundRepository.findForUpdateById(key.getId())
                .orElseThrow(() -> new RoundNotFoundException("No round with that public id"));
        if (round.getStatus() == RoundStatus.COMPLETED) {
            return roundService.toResponse(round);
        }

        openPatients(reviews, key.getWardId());
        List<RoundPatientReview> suspended = reviews.stream()
                .filter(r -> r.getState() == RoundPatientReviewState.SUSPENDED)
                .toList();

        if (!suspended.isEmpty()) {
            Round newRound = new Round();
            newRound.setWardId(round.getWardId());
            newRound.setStatus(RoundStatus.IN_PROGRESS);
            newRound.setCreatedBy(callerUserId);
            newRound.setConductedBy(round.getConductedBy()); // carried-forward reviews stay with the same doctor
            newRound.setStartedAt(Instant.now());
            roundRepository.save(newRound);
            access.wroteWard("CREATE", "ROUND", newRound.getPublicId(), newRound.getWardId());

            for (RoundPatientReview review : suspended) {
                reviewService.carryForward(review.getId(), newRound.getId());
            }
        }

        round.setStatus(RoundStatus.COMPLETED);
        round.setEndedAt(Instant.now());
        roundRepository.save(round);
        access.wroteWard("END", "ROUND", round.getPublicId(), round.getWardId());

        return roundService.toResponse(round);
    }
}