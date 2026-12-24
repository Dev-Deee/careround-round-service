package com.dayo.careround.roundservice.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.dayo.careround.roundservice.TestPatients;
import com.dayo.careround.roundservice.TestTransactions;
import com.dayo.careround.roundservice.data.models.EmergencyEpisode;
import com.dayo.careround.roundservice.data.models.Round;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import com.dayo.careround.roundservice.data.repositories.*;
import com.dayo.careround.roundservice.dto.request.CreateRoundRequest;
import com.dayo.careround.roundservice.dto.request.DeclareEmergencyRequest;
import com.dayo.careround.roundservice.grpc.CareTaskQueryClient;
import com.dayo.careround.roundservice.grpc.WardVerificationClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** FR-3.2: a review opened while the patient's emergency is active is SUSPENDED, never PENDING. */
class EmergencyDuringRoundStartTest {

    private final RoundRepository rounds = mock(RoundRepository.class);
    private final RoundPatientReviewRepository reviews = mock(RoundPatientReviewRepository.class);
    private final EmergencyEpisodeRepository episodes = mock(EmergencyEpisodeRepository.class);
    private final WardVerificationClient wards = mock(WardVerificationClient.class);
    private final RoundService roundService = new RoundService(rounds, reviews, TestPatients.admitted(), wards, episodes, mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final RoundPatientReviewService reviewService = new RoundPatientReviewService(reviews, episodes, roundService, rounds,
            mock(OutboxEventRepository.class), new ObjectMapper(), mock(CareTaskQueryClient.class), TestPatients.admitted(), TestTransactions.direct(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final EmergencyEpisodeService emergencies = new EmergencyEpisodeService(episodes, reviewService,
            mock(OutboxEventRepository.class), new ObjectMapper(), TestPatients.admitted(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final UUID ill = UUID.randomUUID(), well = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        when(wards.wardExists(any())).thenReturn(true);
        when(rounds.save(any())).thenAnswer(i -> { ((Round) i.getArgument(0)).setId(UUID.randomUUID()); return i.getArgument(0); });
        when(episodes.existsByPatientIdAndResolvedAtIsNull(ill)).thenReturn(true);
    }

    @Test
    void aNewRoundOpensThePatientInAnEmergencySuspended() { // listed twice: still one review
        roundService.create(new CreateRoundRequest(UUID.randomUUID(), List.of(ill, well, ill), null), UUID.randomUUID(), "DOCTOR");
        ArgumentCaptor<RoundPatientReview> saved = ArgumentCaptor.forClass(RoundPatientReview.class);
        verify(reviews, times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(RoundPatientReview::getState)
                .containsExactly(RoundPatientReviewState.SUSPENDED, RoundPatientReviewState.PENDING);
        // Under the patients' locks, taken in one fixed order; otherwise an emergency declared right now is missed.
        UUID[] sorted = Stream.of(ill, well).sorted().toArray(UUID[]::new);
        var order = inOrder(episodes);
        order.verify(episodes).lockPatient(sorted[0]);
        order.verify(episodes).lockPatient(sorted[1]);
        order.verify(episodes).existsByPatientIdAndResolvedAtIsNull(ill);
    }

    @Test
    void aCarriedForwardReviewStaysSuspendedWhileTheEmergencyLasts() {
        for (UUID patient : Arrays.asList(ill, well)) {
            RoundPatientReview old = new RoundPatientReview();
            old.setId(UUID.randomUUID());
            old.setPatientId(patient);
            old.setState(RoundPatientReviewState.SUSPENDED);
            when(reviews.findForUpdateById(old.getId())).thenReturn(Optional.of(old));
            reviewService.carryForward(old.getId(), UUID.randomUUID());
        }
        ArgumentCaptor<RoundPatientReview> fresh = ArgumentCaptor.forClass(RoundPatientReview.class);
        verify(reviews, times(2)).save(fresh.capture());
        assertThat(fresh.getAllValues()).extracting(RoundPatientReview::getState)
                .containsExactly(RoundPatientReviewState.SUSPENDED, RoundPatientReviewState.PENDING);
    }

    @Test
    void declaringTakesThePatientsLockBeforeItLooks() {
        when(episodes.saveAndFlush(any())).thenAnswer(i -> { ((EmergencyEpisode) i.getArgument(0)).setId(UUID.randomUUID()); return i.getArgument(0); });
        emergencies.declare(UUID.randomUUID(), new DeclareEmergencyRequest(well, "k"));
        var order = inOrder(episodes, reviews);
        order.verify(episodes).lockPatient(well);
        order.verify(episodes).findByPatientIdAndResolvedAtIsNull(well);
        order.verify(episodes).saveAndFlush(any());
        order.verify(reviews).lockByPatientIdAndState(well, RoundPatientReviewState.PENDING);
    }

    @Test
    void stabilizingLocksThePatientThenTheReviewsThenWritesTheEpisode() {
        EmergencyEpisode episode = new EmergencyEpisode();
        episode.setId(UUID.randomUUID());
        episode.setPatientId(ill);
        when(episodes.findPatientIdById(episode.getId())).thenReturn(Optional.of(ill));
        when(episodes.findById(episode.getId())).thenReturn(Optional.of(episode));
        emergencies.resolve(episode.getId(), UUID.randomUUID());
        var order = inOrder(episodes, reviews);
        order.verify(episodes).lockPatient(ill);
        order.verify(reviews).lockOpenByPatientId(eq(ill), any());
        order.verify(episodes).findById(episode.getId());
        order.verify(episodes).saveAndFlush(episode);
        order.verify(reviews).lockByPatientIdAndState(ill, RoundPatientReviewState.SUSPENDED);
    }
}
