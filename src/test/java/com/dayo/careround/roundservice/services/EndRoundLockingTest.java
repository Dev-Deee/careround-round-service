package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.TestTransactions;
import com.dayo.careround.roundservice.data.models.Round;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import com.dayo.careround.roundservice.data.models.enums.RoundStatus;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.data.repositories.OutboxEventRepository;
import com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import com.dayo.careround.roundservice.dto.request.ResolveReviewRequest;
import com.dayo.careround.roundservice.grpc.CareTaskQueryClient;
import com.dayo.careround.roundservice.grpc.ChargeVerificationClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Ending a round and resolving a review never act on a copy read before the lock. */
class EndRoundLockingTest {

    private final RoundRepository rounds = mock(RoundRepository.class);
    private final RoundPatientReviewRepository reviews = mock(RoundPatientReviewRepository.class);
    private final ChargeVerificationClient charge = mock(ChargeVerificationClient.class);
    private final RoundService roundService = mock(RoundService.class);
    private final RoundPatientReviewService reviewService = new RoundPatientReviewService(reviews, mock(EmergencyEpisodeRepository.class),
            roundService, rounds, mock(OutboxEventRepository.class), new ObjectMapper(), mock(CareTaskQueryClient.class),
            com.dayo.careround.roundservice.TestPatients.admitted(), com.dayo.careround.roundservice.TestTransactions.direct(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final RoundLifecycleService lifecycle = new RoundLifecycleService(rounds, reviews, reviewService, charge, roundService,
            TestTransactions.direct(), com.dayo.careround.roundservice.TestPatients.admitted(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final UUID caller = UUID.randomUUID();

    private Round round(RoundStatus status) {
        Round r = new Round();
        r.setId(UUID.randomUUID());
        r.setWardId(UUID.randomUUID());
        r.setStatus(status);
        RoundRepository.RoundKey key = new RoundRepository.RoundKey() {
            public UUID getId() { return r.getId(); }
            public UUID getWardId() { return r.getWardId(); }
        };
        when(rounds.findKeyByPublicId(r.getPublicId())).thenReturn(Optional.of(key));
        when(rounds.findForUpdateById(r.getId())).thenReturn(Optional.of(r));
        return r;
    }

    private RoundPatientReview review(Round round, RoundPatientReviewState state) {
        RoundPatientReview v = new RoundPatientReview();
        v.setId(UUID.randomUUID());
        v.setRoundId(round.getId());
        v.setPatientId(UUID.randomUUID());
        v.setState(state);
        when(reviews.findPatientIdById(v.getId())).thenReturn(Optional.of(v.getPatientId()));
        when(reviews.findForUpdateById(v.getId())).thenReturn(Optional.of(v));
        return v;
    }

    @Test
    void endingLocksReviewsThenTheRoundAfterWardServiceAnswered() {
        Round r = round(RoundStatus.IN_PROGRESS);
        RoundPatientReview suspended = review(r, RoundPatientReviewState.SUSPENDED);
        RoundPatientReview discharged = review(r, RoundPatientReviewState.DISCHARGED);
        when(charge.isActiveChargeNurse(r.getWardId(), caller)).thenReturn(true);
        when(reviews.lockByRoundId(r.getId())).thenReturn(List.of(suspended, discharged));

        lifecycle.endRound(r.getPublicId(), caller, "NURSE");

        var order = inOrder(charge, reviews, rounds);
        order.verify(charge).isActiveChargeNurse(r.getWardId(), caller);
        order.verify(reviews).lockByRoundId(r.getId());
        order.verify(rounds).findForUpdateById(r.getId());
        verify(rounds, never()).findByPublicId(any()); // an earlier load would leave a stale copy in the session
        assertThat(r.getStatus()).isEqualTo(RoundStatus.COMPLETED);
        assertThat(suspended.getState()).isEqualTo(RoundPatientReviewState.CARRIED_FORWARD);
        assertThat(discharged.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
        verify(reviews, never()).saveAndFlush(discharged);
        verify(reviews, times(1)).save(any()); // one fresh review: only the suspended patient's
    }

    @Test
    void aRoundAlreadyEndedIsNotEndedAgain() {
        Round r = round(RoundStatus.COMPLETED);
        Instant ended = Instant.parse("2026-12-23T08:00:00Z");
        r.setEndedAt(ended);
        RoundPatientReview carried = review(r, RoundPatientReviewState.CARRIED_FORWARD);
        when(reviews.lockByRoundId(r.getId())).thenReturn(List.of(carried));

        lifecycle.endRound(r.getPublicId(), caller, "DOCTOR");

        assertThat(r.getEndedAt()).isEqualTo(ended);
        verify(rounds, never()).save(any());
        verify(reviews, never()).save(any());
    }

    @Test
    void theFirstResolveReadsTheRoundOnlyUnderItsLock() {
        Round r = round(RoundStatus.COMPLETED); // ended by someone else while the resolve waited
        RoundPatientReview v = review(r, RoundPatientReviewState.PENDING);
        v.setTasksAcknowledged(true);
        v.setClinicalNoteId(UUID.randomUUID());
        UUID doctor = UUID.randomUUID();

        reviewService.resolve(v.getId(), doctor, new ResolveReviewRequest("Stable"));

        var order = inOrder(reviews, rounds);
        order.verify(reviews).saveAndFlush(v);
        order.verify(rounds).findForUpdateById(r.getId());
        assertThat(r.getConductedBy()).isEqualTo(doctor);
        assertThat(r.getStatus()).isEqualTo(RoundStatus.COMPLETED);
    }
}
