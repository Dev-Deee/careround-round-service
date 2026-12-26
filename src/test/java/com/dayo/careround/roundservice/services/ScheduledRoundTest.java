package com.dayo.careround.roundservice.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.dayo.careround.roundservice.TestPatients;
import com.dayo.careround.roundservice.TestTransactions;
import com.dayo.careround.roundservice.data.models.EmergencyEpisode;
import com.dayo.careround.roundservice.data.models.Round;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import com.dayo.careround.roundservice.data.models.enums.RoundStatus;
import com.dayo.careround.roundservice.data.repositories.*;
import com.dayo.careround.roundservice.dto.request.AcknowledgeTasksRequest;
import com.dayo.careround.roundservice.dto.request.CreateRoundRequest;
import com.dayo.careround.roundservice.dto.request.ResolveReviewRequest;
import com.dayo.careround.roundservice.exception.NotAuthorizedToEndRoundException;
import com.dayo.careround.roundservice.exception.ReviewNotResolvableException;
import com.dayo.careround.roundservice.exception.RoundNotStartableException;
import com.dayo.careround.roundservice.grpc.CareTaskQueryClient;
import com.dayo.careround.roundservice.grpc.ChargeVerificationClient;
import com.dayo.careround.roundservice.grpc.WardVerificationClient;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 11c: rounds planned ahead, and acknowledging tasks one by one. */
class ScheduledRoundTest {

    private final RoundRepository rounds = mock(RoundRepository.class);
    private final RoundPatientReviewRepository reviews = mock(RoundPatientReviewRepository.class);
    private final EmergencyEpisodeRepository episodes = mock(EmergencyEpisodeRepository.class);
    private final CareTaskQueryClient careTasks = mock(CareTaskQueryClient.class);
    private final ChargeVerificationClient charge = mock(ChargeVerificationClient.class);
    private final WardVerificationClient wards = mock(WardVerificationClient.class);
    private final RoundService roundService = new RoundService(rounds, reviews, TestPatients.admitted(), wards, episodes, mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final RoundPatientReviewService reviewService = new RoundPatientReviewService(reviews, episodes, roundService, rounds,
            mock(OutboxEventRepository.class), new ObjectMapper(), careTasks, TestPatients.admitted(), TestTransactions.direct(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final RoundLifecycleService lifecycle = new RoundLifecycleService(rounds, reviews, reviewService, charge, roundService,
            TestTransactions.direct(), TestPatients.admitted(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final UUID caller = UUID.randomUUID();
    private final Round round = new Round();
    private final RoundPatientReview review = new RoundPatientReview();

    @BeforeEach
    void setUp() {
        when(wards.wardExists(any())).thenReturn(true);
        when(rounds.save(any())).thenAnswer(i -> {
            Round saved = i.getArgument(0);
            if (saved.getId() == null) saved.setId(UUID.randomUUID());
            return saved;
        });
        round.setId(UUID.randomUUID());
        round.setWardId(UUID.randomUUID());
        round.setStatus(RoundStatus.SCHEDULED);
        when(rounds.findKeyByPublicId(round.getPublicId())).thenReturn(Optional.of(new RoundRepository.RoundKey() {
            public UUID getId() { return round.getId(); }
            public UUID getWardId() { return round.getWardId(); }
        }));
        when(rounds.findForUpdateById(round.getId())).thenReturn(Optional.of(round));
        round.setScheduledFor(Instant.now().plusSeconds(60));
        when(rounds.neverStarted(round.getId())).thenAnswer(i -> round.getScheduledFor() != null && round.getStartedAt() == null);
        review.setId(UUID.randomUUID());
        review.setRoundId(round.getId());
        review.setPatientId(UUID.randomUUID());
        review.setState(RoundPatientReviewState.PENDING);
        when(reviews.lockByRoundId(round.getId())).thenReturn(List.of(review));
        when(reviews.findPatientIdById(review.getId())).thenReturn(Optional.of(review.getPatientId()));
        when(reviews.findForUpdateById(review.getId())).thenReturn(Optional.of(review));
    }

    private void begun() {
        round.setStatus(RoundStatus.IN_PROGRESS);
        round.setStartedAt(Instant.now());
    }

    private void start(String role) {
        lifecycle.startRound(round.getPublicId(), caller, role);
    }

    @Test
    void aRoundWithATimeIsScheduledAndOneWithoutStartsNow() {
        Instant at = Instant.now().plusSeconds(3600);
        var planned = roundService.create(new CreateRoundRequest(UUID.randomUUID(), List.of(), at), caller, "DOCTOR");
        assertThat(planned.status()).isEqualTo(RoundStatus.SCHEDULED);
        assertThat(planned.scheduledFor()).isEqualTo(at);
        assertThat(planned.startedAt()).isNull();
        var now = roundService.create(new CreateRoundRequest(UUID.randomUUID(), List.of(), null), caller, "DOCTOR");
        assertThat(now.status()).isEqualTo(RoundStatus.IN_PROGRESS);
        assertThat(now.startedAt()).isNotNull();
    }

    @Test
    void aTimeInThePastAndAnEmptySelectionAreInvalid() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var v = factory.getValidator();
            assertThat(v.validate(new CreateRoundRequest(UUID.randomUUID(), List.of(), Instant.now().minusSeconds(1)))).hasSize(1);
            assertThat(v.validate(new AcknowledgeTasksRequest(Set.of()))).hasSize(1);
            assertThat(v.validate(new AcknowledgeTasksRequest(null))).hasSize(1);
        }
    }

    @Test
    void aDoctorStartsItOnceAndLocksReviewsBeforeTheRound() {
        start("DOCTOR");
        Instant startedAt = round.getStartedAt();
        assertThat(startedAt.getNano() % 1000).isZero(); // the database keeps microseconds
        assertThat(round.getStatus()).isEqualTo(RoundStatus.IN_PROGRESS);
        assertThat(round.getConductedBy()).isEqualTo(caller);
        InOrder order = inOrder(reviews, rounds);
        order.verify(reviews).lockByRoundId(round.getId());
        order.verify(rounds).findForUpdateById(round.getId());
        start("DOCTOR");
        assertThat(round.getStartedAt()).isEqualTo(startedAt);
        verify(rounds, times(1)).save(round);
    }

    @Test
    void onlyADoctorOrTheActiveChargeNurseStartsIt() {
        assertThatThrownBy(() -> start("NURSE")).isInstanceOf(NotAuthorizedToEndRoundException.class);
        assertThatThrownBy(() -> start("ADMIN")).isInstanceOf(NotAuthorizedToEndRoundException.class);
        when(charge.isActiveChargeNurse(round.getWardId(), caller)).thenReturn(true);
        start("NURSE");
        assertThat(round.getStatus()).isEqualTo(RoundStatus.IN_PROGRESS);
        assertThat(round.getConductedBy()).isNull();
    }

    @Test
    void theDoctorWhoStartsItTakesItFromThePlanner() {
        round.setConductedBy(UUID.randomUUID());
        start("DOCTOR");
        assertThat(round.getConductedBy()).isEqualTo(caller);
        lifecycle.startRound(round.getPublicId(), UUID.randomUUID(), "DOCTOR"); // running already: it stays with the first
        assertThat(round.getConductedBy()).isEqualTo(caller);
    }

    @Test
    void aRoundTheChargeNurseStartsStaysWithItsPlanner() {
        UUID planner = UUID.randomUUID();
        round.setConductedBy(planner);
        when(charge.isActiveChargeNurse(round.getWardId(), caller)).thenReturn(true);
        start("NURSE");
        assertThat(round.getConductedBy()).isEqualTo(planner);
    }

    @Test
    void theFirstDoctorToWorkOnAReviewTakesARoundWithoutADoctor() {
        begun();
        UUID a = UUID.randomUUID(), second = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenReturn(Set.of(a));
        reviewService.acknowledgeTasks(review.getId(), Set.of(a), caller);
        assertThat(round.getConductedBy()).isEqualTo(caller);
        InOrder order = inOrder(reviews, rounds);
        order.verify(reviews).findForUpdateById(review.getId());
        order.verify(reviews).flush();
        order.verify(rounds).findForUpdateById(round.getId());
        var note = new com.dayo.careround.roundservice.data.models.Note();
        note.setPatientId(review.getPatientId());
        note.setContext(com.dayo.careround.roundservice.data.models.enums.NoteContext.ROUND);
        note.setAuthorId(second);
        reviewService.attachNote(review.getId(), note);
        assertThat(round.getConductedBy()).isEqualTo(caller);
        round.setConductedBy(null);
        reviewService.attachNote(review.getId(), note);
        assertThat(round.getConductedBy()).isEqualTo(second);
    }

    @Test
    void aCompletedRoundCannotStart() {
        round.setStatus(RoundStatus.COMPLETED);
        assertThatThrownBy(() -> start("DOCTOR")).isInstanceOf(RoundNotStartableException.class);
        assertThat(round.getStatus()).isEqualTo(RoundStatus.COMPLETED);
    }

    @Test
    void aPatientInAnEmergencyIsSuspendedAtTheStart() {
        EmergencyEpisode episode = new EmergencyEpisode();
        episode.setPatientId(review.getPatientId());
        when(episodes.lockActiveByPatientIds(List.of(review.getPatientId()))).thenReturn(List.of(episode));
        start("DOCTOR");
        assertThat(review.getState()).isEqualTo(RoundPatientReviewState.SUSPENDED);
    }

    private void startWith(com.dayo.careround.roundservice.grpc.PatientVerificationClient patients) {
        new RoundLifecycleService(rounds, reviews, reviewService, charge, roundService, TestTransactions.direct(), patients, mock(com.dayo.careround.roundservice.audit.PatientAccess.class))
                .startRound(round.getPublicId(), caller, "DOCTOR");
    }

    @Test
    void aPatientWhoLeftUnnoticedIsClosedAtTheStartAndAnEmptyRoundIsCompleted() {
        when(reviews.findPatientIdsByRoundIdAndStateIn(eq(round.getId()), any())).thenReturn(List.of(review.getPatientId()));
        when(reviews.findByRoundId(round.getId())).thenReturn(List.of(review));
        startWith(TestPatients.discharged());
        assertThat(review.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
        assertThat(round.getStatus()).isEqualTo(RoundStatus.COMPLETED);
    }

    @Test
    void aClosedReviewIsNotTouchedAtTheStart() {
        review.setState(RoundPatientReviewState.CARRIED_FORWARD);
        when(reviews.findPatientIdsByRoundIdAndStateIn(eq(round.getId()), any())).thenReturn(List.of(review.getPatientId()));
        startWith(TestPatients.discharged());
        assertThat(review.getState()).isEqualTo(RoundPatientReviewState.CARRIED_FORWARD);
    }

    @Test
    void theRoundStartsWhenPatientServiceDoesNotAnswer() {
        when(reviews.findPatientIdsByRoundIdAndStateIn(eq(round.getId()), any())).thenReturn(List.of(review.getPatientId()));
        startWith(TestPatients.down());
        assertThat(round.getStatus()).isEqualTo(RoundStatus.IN_PROGRESS);
        assertThat(review.getState()).isEqualTo(RoundPatientReviewState.PENDING);
    }

    @Test
    void oneUnansweredPatientDoesNotHideTheDischargeOfAnother() {
        UUID other = UUID.randomUUID();
        when(reviews.findPatientIdsByRoundIdAndStateIn(eq(round.getId()), any())).thenReturn(List.of(other, review.getPatientId()));
        var patients = TestPatients.discharged();
        doThrow(new io.grpc.StatusRuntimeException(io.grpc.Status.INTERNAL)).when(patients).lookup(other);
        startWith(patients);
        assertThat(review.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
    }

    @Test
    void aSlowPatientServiceDoesNotHoldUpTheStart() {
        when(reviews.findPatientIdsByRoundIdAndStateIn(eq(round.getId()), any())).thenReturn(List.of(review.getPatientId()));
        var patients = TestPatients.discharged();
        var slow = new RoundLifecycleService(rounds, reviews, reviewService, charge, roundService, TestTransactions.direct(), patients, mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
        slow.dischargeCheckTime = java.time.Duration.ZERO; // the time is used up
        slow.startRound(round.getPublicId(), caller, "DOCTOR");
        verifyNoInteractions(patients);
        assertThat(round.getStatus()).isEqualTo(RoundStatus.IN_PROGRESS);
    }

    @Test
    void aRepeatedStartAsksNobody() {
        begun();
        when(reviews.findPatientIdsByRoundIdAndStateIn(eq(round.getId()), any())).thenReturn(List.of(review.getPatientId()));
        var patients = TestPatients.discharged();
        startWith(patients);
        verifyNoInteractions(patients);
    }

    @Test
    void nothingIsAcknowledgedOrResolvedBeforeTheStart() {
        assertThatThrownBy(() -> reviewService.acknowledgeTasks(review.getId(), Set.of(UUID.randomUUID()), caller)).isInstanceOf(ReviewNotResolvableException.class);
        assertThatThrownBy(() -> reviewService.resolve(review.getId(), caller, mock(ResolveReviewRequest.class)))
                .isInstanceOf(ReviewNotResolvableException.class).hasMessageContaining("was not started");
        verify(reviews, never()).save(any());
        start("DOCTOR");
        UUID task = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenReturn(Set.of(task));
        reviewService.acknowledgeTasks(review.getId(), Set.of(task), caller);
        assertThat(review.isTasksAcknowledged()).isTrue();
    }

    @Test
    void aNoteIsNotAttachedBeforeTheStart() {
        var note = new com.dayo.careround.roundservice.data.models.Note();
        note.setId(UUID.randomUUID());
        note.setPatientId(review.getPatientId());
        note.setContext(com.dayo.careround.roundservice.data.models.enums.NoteContext.ROUND);
        assertThatThrownBy(() -> reviewService.attachNote(review.getId(), note)).isInstanceOf(ReviewNotResolvableException.class);
        assertThat(review.getClinicalNoteId()).isNull();
        begun();
        reviewService.attachNote(review.getId(), note);
        assertThat(review.getClinicalNoteId()).isEqualTo(note.getId());
    }

    @Test
    void acknowledgementsAddUpUntilEveryPendingTaskIsCovered() {
        begun();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenReturn(Set.of(a, b));
        reviewService.acknowledgeTasks(review.getId(), Set.of(a), caller);
        assertThat(review.isTasksAcknowledged()).isFalse();
        assertThat(review.acknowledgedTaskIds()).containsExactly(a);
        reviewService.acknowledgeTasks(review.getId(), Set.of(b), caller);
        assertThat(review.isTasksAcknowledged()).isTrue();
        assertThat(review.acknowledgedTaskIds()).containsExactlyInAnyOrder(a, b);
    }

    @Test
    void aTaskThatIsNotPendingForThePatientIsRefused() {
        begun();
        UUID a = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenReturn(Set.of(a));
        assertThatThrownBy(() -> reviewService.acknowledgeTasks(review.getId(), Set.of(a, UUID.randomUUID()), caller))
                .isInstanceOf(ReviewNotResolvableException.class);
        assertThat(review.acknowledgedTaskIds()).isEmpty();
    }

    @Test
    void aCancelledRoundThatNeverStartedCannotBeWorkedOn() {
        when(charge.isActiveChargeNurse(any(), any())).thenReturn(true);
        lifecycle.endRound(round.getPublicId(), caller, "NURSE");
        assertThat(round.getStatus()).isEqualTo(RoundStatus.COMPLETED);
        assertThatThrownBy(() -> reviewService.acknowledgeTasks(review.getId(), Set.of(UUID.randomUUID()), caller)).isInstanceOf(ReviewNotResolvableException.class);
        assertThatThrownBy(() -> reviewService.resolve(review.getId(), caller, mock(ResolveReviewRequest.class)))
                .isInstanceOf(ReviewNotResolvableException.class).hasMessageContaining("was not started");
    }

    @Test
    void resolvingWorksOnceTheOtherTasksWereCompletedInstead() {
        begun();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenReturn(Set.of(a, b));
        reviewService.acknowledgeTasks(review.getId(), Set.of(a), caller);
        review.setClinicalNoteId(UUID.randomUUID());
        ResolveReviewRequest request = mock(ResolveReviewRequest.class);
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenAnswer(i -> new java.util.HashSet<>(Set.of(a, b)));
        assertThatThrownBy(() -> reviewService.resolve(review.getId(), caller, request)).hasMessageContaining("not acknowledged");
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenAnswer(i -> new java.util.HashSet<>(Set.of(a))); // b was completed
        reviewService.resolve(review.getId(), caller, request);
        assertThat(review.getState()).isEqualTo(RoundPatientReviewState.RESOLVED);
    }

    @Test
    void aTimeMoreThanAYearAheadIsRefused() {
        assertThatThrownBy(() -> roundService.create(new CreateRoundRequest(UUID.randomUUID(), List.of(), Instant.now().plusSeconds(400L * 86400)), caller, "DOCTOR"))
                .isInstanceOf(com.dayo.careround.roundservice.exception.BadRequestException.class);
    }

    @Test
    void stabilizingLocksTheReviewsThenWritesTheEpisodeThenReopens() {
        EmergencyEpisode episode = new EmergencyEpisode();
        episode.setId(UUID.randomUUID());
        episode.setPatientId(review.getPatientId());
        when(episodes.findById(episode.getId())).thenReturn(Optional.of(episode));
        when(episodes.findPatientIdById(episode.getId())).thenReturn(Optional.of(episode.getPatientId()));
        new EmergencyEpisodeService(episodes, reviewService, mock(OutboxEventRepository.class), new ObjectMapper(), TestPatients.admitted(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class))
                .resolve(episode.getId(), caller);
        InOrder order = inOrder(reviews, episodes);
        order.verify(reviews).lockOpenByPatientId(any(), any());
        order.verify(episodes).saveAndFlush(episode);
        order.verify(reviews).lockByPatientIdAndState(review.getPatientId(), RoundPatientReviewState.SUSPENDED);
    }

    @Test
    void aRepeatKeepsTheFirstPersonAndTimeEvenAfterTheTaskWasCompleted() {
        begun();
        UUID a = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenReturn(Set.of(a));
        reviewService.acknowledgeTasks(review.getId(), Set.of(a), caller);
        var first = review.getTaskAcknowledgements().iterator().next();
        assertThat(first.getAcknowledgedBy()).isEqualTo(caller);
        assertThat(first.getAcknowledgedAt()).isNotNull();
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenReturn(Set.of());
        reviewService.acknowledgeTasks(review.getId(), Set.of(a), UUID.randomUUID());
        assertThat(review.getTaskAcknowledgements()).containsExactly(first);
        assertThat(review.getTaskAcknowledgements().iterator().next().getAcknowledgedBy()).isEqualTo(caller);
    }

    @Test
    void withNothingPendingNoAcknowledgementIsNeeded() {
        begun();
        review.setClinicalNoteId(UUID.randomUUID());
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenAnswer(i -> new java.util.HashSet<UUID>());
        reviewService.resolve(review.getId(), caller, mock(ResolveReviewRequest.class));
        assertThat(review.getState()).isEqualTo(RoundPatientReviewState.RESOLVED);
    }

    @Test
    void theTaskPathOfTheRoundReachesThePatientsReview() {
        begun();
        UUID a = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(review.getPatientId())).thenReturn(Set.of(a));
        when(rounds.findByPublicId(round.getPublicId())).thenReturn(Optional.of(round));
        RoundPatientReview closed = new RoundPatientReview(); // an old round may hold the patient twice
        closed.setState(RoundPatientReviewState.RESOLVED);
        when(reviews.findByRoundIdAndPatientId(round.getId(), review.getPatientId())).thenReturn(List.of(closed, review));
        reviewService.acknowledgeTask(round.getPublicId(), review.getPatientId(), a, caller);
        assertThat(review.acknowledgedTaskIds()).containsExactly(a);
        assertThatThrownBy(() -> reviewService.acknowledgeTask(round.getPublicId(), UUID.randomUUID(), a, caller))
                .isInstanceOf(com.dayo.careround.roundservice.exception.ReviewNotFoundException.class);
    }

    @Test
    void otherServicesAreAskedBeforeTheTransactionOpens() {
        var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(charge.isActiveChargeNurse(any(), any())).thenReturn(true);
        var patients = TestPatients.admitted();
        when(reviews.findPatientIdsByRoundIdAndStateIn(eq(round.getId()), any())).thenReturn(List.of(review.getPatientId()));
        new RoundLifecycleService(rounds, reviews, reviewService, charge, roundService,
                new org.springframework.transaction.support.TransactionTemplate(manager), patients, mock(com.dayo.careround.roundservice.audit.PatientAccess.class)).startRound(round.getPublicId(), caller, "NURSE");
        var order = inOrder(charge, patients, manager, reviews, rounds);
        order.verify(charge).isActiveChargeNurse(any(), any());
        order.verify(patients).lookup(review.getPatientId());
        order.verify(manager).getTransaction(any());
        order.verify(reviews).lockByRoundId(round.getId());
        order.verify(rounds).findForUpdateById(round.getId());
        verify(patients, times(1)).lookup(any()); // and not again inside it
        order.verify(manager).commit(any());
    }

    @Test
    void startingIsNotTransactionalItself() throws Exception { // the annotation would open the transaction before the call
        var start = RoundLifecycleService.class.getMethod("startRound", UUID.class, UUID.class, String.class);
        for (var annotation : List.of(org.springframework.transaction.annotation.Transactional.class, jakarta.transaction.Transactional.class)) {
            assertThat(start.isAnnotationPresent(annotation)).isFalse();
            assertThat(RoundLifecycleService.class.isAnnotationPresent(annotation)).isFalse();
        }
    }
}
