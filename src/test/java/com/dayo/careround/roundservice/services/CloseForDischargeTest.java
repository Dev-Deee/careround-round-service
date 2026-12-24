package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.data.models.Round;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import com.dayo.careround.roundservice.data.models.enums.RoundStatus;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.data.repositories.OutboxEventRepository;
import com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import com.dayo.careround.roundservice.grpc.CareTaskQueryClient;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import com.dayo.careround.roundservice.grpc.WardVerificationClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CloseForDischargeTest {

    private final RoundPatientReviewRepository reviews = mock(RoundPatientReviewRepository.class);
    private final RoundRepository rounds = mock(RoundRepository.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final RoundService roundService = spy(new RoundService(rounds, reviews, mock(PatientVerificationClient.class),
            mock(WardVerificationClient.class), mock(EmergencyEpisodeRepository.class), mock(com.dayo.careround.roundservice.audit.PatientAccess.class)));
    private final RoundPatientReviewService service = new RoundPatientReviewService(reviews, mock(EmergencyEpisodeRepository.class),
            roundService, rounds, outbox, new ObjectMapper(), mock(CareTaskQueryClient.class),
            com.dayo.careround.roundservice.TestPatients.admitted(), com.dayo.careround.roundservice.TestTransactions.direct(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final UUID patient = UUID.randomUUID();

    private RoundPatientReview review(UUID roundId, UUID patientId, RoundPatientReviewState state) {
        RoundPatientReview r = new RoundPatientReview();
        r.setId(UUID.randomUUID());
        r.setRoundId(roundId);
        r.setPatientId(patientId);
        r.setState(state);
        return r;
    }

    private Round round(UUID id) {
        Round r = new Round();
        r.setId(id);
        r.setWardId(UUID.randomUUID());
        r.setStatus(RoundStatus.IN_PROGRESS);
        when(rounds.findById(id)).thenReturn(Optional.of(r));
        when(rounds.existsById(id)).thenReturn(true);
        when(rounds.findForUpdateById(id)).thenReturn(Optional.of(r));
        return r;
    }

    @Test
    void pendingAndSuspendedReviewsBecomeDischargedAndPublishNothing() {
        UUID r1 = UUID.randomUUID(), r2 = UUID.randomUUID();
        round(r1); round(r2);
        RoundPatientReview pending = review(r1, patient, RoundPatientReviewState.PENDING);
        RoundPatientReview suspended = review(r2, patient, RoundPatientReviewState.SUSPENDED);
        when(reviews.lockOpenByPatientId(eq(patient), anyCollection())).thenReturn(List.of(pending, suspended));
        when(reviews.findByRoundId(any())).thenReturn(List.of());

        assertThat(service.closeForDischarge(patient)).isEqualTo(2);

        assertThat(pending.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
        assertThat(suspended.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
        verify(reviews).lockOpenByPatientId(patient, List.of(RoundPatientReviewState.PENDING, RoundPatientReviewState.SUSPENDED));
        verify(roundService).recheckCompletion(r1);
        verify(roundService).recheckCompletion(r2);
        verifyNoInteractions(outbox); // no PATIENT_REVIEW_COMPLETED
        verify(rounds).findForUpdateById(r1); // completion is re-derived under the round's row lock
    }

    @Test
    void aRoundWhoseOtherReviewsAreResolvedCompletesWhenTheLastPatientIsDischarged() {
        UUID id = UUID.randomUUID();
        Round round = round(id);
        RoundPatientReview mine = review(id, patient, RoundPatientReviewState.PENDING);
        RoundPatientReview other = review(id, UUID.randomUUID(), RoundPatientReviewState.RESOLVED);
        when(reviews.lockOpenByPatientId(eq(patient), anyCollection())).thenReturn(List.of(mine));
        when(reviews.findByRoundId(id)).thenReturn(List.of(mine, other));

        service.closeForDischarge(patient);

        assertThat(round.getStatus()).isEqualTo(RoundStatus.COMPLETED);
        assertThat(round.getEndedAt()).isNotNull();
    }

    @Test
    void aRoundWithAnotherOpenReviewStaysInProgress() {
        UUID id = UUID.randomUUID();
        Round round = round(id);
        RoundPatientReview mine = review(id, patient, RoundPatientReviewState.PENDING);
        RoundPatientReview other = review(id, UUID.randomUUID(), RoundPatientReviewState.PENDING);
        when(reviews.lockOpenByPatientId(eq(patient), anyCollection())).thenReturn(List.of(mine));
        when(reviews.findByRoundId(id)).thenReturn(List.of(mine, other));

        service.closeForDischarge(patient);

        assertThat(round.getStatus()).isEqualTo(RoundStatus.IN_PROGRESS);
    }

    @Test
    void aReviewInARoundAlreadyEndedIsClosedAndTheRoundIsUntouched() {
        UUID id = UUID.randomUUID();
        Round ended = round(id);
        java.time.Instant at = java.time.Instant.parse("2026-12-23T08:00:00Z");
        ended.setStatus(RoundStatus.COMPLETED);
        ended.setEndedAt(at);
        RoundPatientReview left = review(id, patient, RoundPatientReviewState.PENDING);
        when(reviews.lockOpenByPatientId(eq(patient), anyCollection())).thenReturn(List.of(left));
        when(reviews.findByRoundId(id)).thenReturn(List.of(left));

        assertThat(service.closeForDischarge(patient)).isEqualTo(1);

        assertThat(left.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
        assertThat(ended.getEndedAt()).isEqualTo(at);
        verify(rounds, never()).save(any());
    }

    @Test
    void aReviewWithoutARoundDoesNotStopTheDischarge() {
        RoundPatientReview orphan = review(UUID.randomUUID(), patient, RoundPatientReviewState.PENDING);
        when(reviews.lockOpenByPatientId(eq(patient), anyCollection())).thenReturn(List.of(orphan));

        assertThat(service.closeForDischarge(patient)).isEqualTo(1);

        assertThat(orphan.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
    }

    @Test
    void aRedeliveryFindsNothingOpenAndChangesNothing() {
        when(reviews.lockOpenByPatientId(eq(patient), anyCollection())).thenReturn(List.of());

        assertThat(service.closeForDischarge(patient)).isZero();

        verify(reviews, never()).save(any());
        verify(roundService, never()).recheckCompletion(any());
    }

    @Test
    void anEventWithoutAPatientIdIsRejectedForTheDeadLetterTopic() throws Exception {
        ObjectMapper json = new ObjectMapper();
        assertThatThrownBy(() -> PatientDischargedConsumer.patientIdOf(json.readTree("{}"), "k"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PatientDischargedConsumer.patientIdOf(json.readTree("{\"patientPublicId\":\"x\"}"), "k"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(PatientDischargedConsumer.patientIdOf(json.readTree("{\"patientPublicId\":\"" + patient + "\"}"), "k"))
                .isEqualTo(patient);
    }

    // A discharge locks the review, then the round. Everything else must write its reviews before it locks the round.

    @Test
    void resolveWritesTheReviewBeforeItLocksTheRound() {
        UUID r1 = UUID.randomUUID();
        round(r1).setConductedBy(UUID.randomUUID());
        RoundPatientReview review = review(r1, patient, RoundPatientReviewState.PENDING);
        review.setTasksAcknowledged(true);
        review.setClinicalNoteId(UUID.randomUUID());
        when(reviews.findPatientIdById(review.getId())).thenReturn(Optional.of(patient));
        when(reviews.findForUpdateById(review.getId())).thenReturn(Optional.of(review));
        when(reviews.findByRoundId(r1)).thenReturn(List.of(review));

        service.resolve(review.getId(), UUID.randomUUID(), new com.dayo.careround.roundservice.dto.request.ResolveReviewRequest("Stable"));

        var order = inOrder(reviews, rounds);
        order.verify(reviews).saveAndFlush(review);
        order.verify(rounds, atLeastOnce()).findForUpdateById(r1);
    }

    @Test
    void carryForwardWritesTheReviewAndLeavesTheRoundToEndRound() {
        UUID r1 = UUID.randomUUID();
        RoundPatientReview review = review(r1, patient, RoundPatientReviewState.SUSPENDED);
        when(reviews.findPatientIdById(review.getId())).thenReturn(Optional.of(patient));
        when(reviews.findForUpdateById(review.getId())).thenReturn(Optional.of(review));

        service.carryForward(review.getId(), UUID.randomUUID());

        assertThat(review.getState()).isEqualTo(RoundPatientReviewState.CARRIED_FORWARD);
        verify(reviews).saveAndFlush(review);
        verify(rounds, never()).findForUpdateById(any());
    }

    @Test
    void theConsumerSearchesAgainForAReviewCarriedIntoANewRoundWhileItWaited() throws Exception {
        RoundPatientReviewService closing = mock(RoundPatientReviewService.class);
        when(closing.closeForDischarge(patient)).thenReturn(0, 1, 0);

        new PatientDischargedConsumer(closing, new ObjectMapper()).handle(new org.apache.kafka.clients.consumer.ConsumerRecord<>(
                "PATIENT_DISCHARGED", 0, 0, "k", "{\"patientPublicId\":\"" + patient + "\"}"));

        verify(closing, times(3)).closeForDischarge(patient);
    }
}
