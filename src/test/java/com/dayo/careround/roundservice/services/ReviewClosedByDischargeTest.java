package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.TestPatients;
import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import com.dayo.careround.roundservice.data.models.enums.NoteStatus;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.data.repositories.NoteAddendumRepository;
import com.dayo.careround.roundservice.data.repositories.NoteRepository;
import com.dayo.careround.roundservice.data.repositories.OutboxEventRepository;
import com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import com.dayo.careround.roundservice.dto.request.ResolveReviewRequest;
import com.dayo.careround.roundservice.exception.NoteReviewMismatchException;
import com.dayo.careround.roundservice.exception.PatientServiceUnavailableException;
import com.dayo.careround.roundservice.exception.ReviewNotResolvableException;
import com.dayo.careround.roundservice.grpc.CareTaskQueryClient;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Acknowledging tasks or committing a note never reopens a review that a discharge closed. */
class ReviewClosedByDischargeTest {

    private final RoundPatientReviewRepository reviews = mock(RoundPatientReviewRepository.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final CareTaskQueryClient careTasks = mock(CareTaskQueryClient.class);
    private final RoundService roundService = mock(RoundService.class);
    private final NoteRepository notes = mock(NoteRepository.class);
    private final PatientVerificationClient patients = mock(PatientVerificationClient.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final RoundPatientReviewService service = new RoundPatientReviewService(reviews, mock(EmergencyEpisodeRepository.class),
            roundService, mock(RoundRepository.class), outbox, new ObjectMapper(), careTasks, patients,
            new org.springframework.transaction.support.TransactionTemplate(transactions), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    private final NoteService noteService = new NoteService(notes, mock(NoteAddendumRepository.class), service, mock(RoundRepository.class),
            TestPatients.admitted(), mock(EmergencyEpisodeRepository.class), com.dayo.careround.roundservice.TestTransactions.direct(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class), mock(com.dayo.careround.roundservice.audit.PatientWards.class));

    private RoundPatientReview review(RoundPatientReviewState state) {
        RoundPatientReview r = new RoundPatientReview();
        r.setId(UUID.randomUUID());
        r.setRoundId(UUID.randomUUID());
        r.setPatientId(UUID.randomUUID());
        r.setState(state);
        when(patients.lookup(r.getPatientId())).thenReturn(TestPatients.reply("ADMITTED", UUID.randomUUID()));
        when(reviews.findPatientIdById(r.getId())).thenReturn(Optional.of(r.getPatientId()));
        when(reviews.findForUpdateById(r.getId())).thenReturn(Optional.of(r));
        return r;
    }

    private Note draft(UUID patientId) {
        Note n = new Note();
        n.setId(UUID.randomUUID());
        n.setAuthorId(UUID.randomUUID());
        n.setPatientId(patientId);
        n.setContext(NoteContext.ROUND);
        n.setStatus(NoteStatus.DRAFT);
        when(notes.findById(n.getId())).thenReturn(Optional.of(n));
        return n;
    }

    @Test
    void acknowledgingIsRefusedAndWritesNothing() {
        RoundPatientReview r = review(RoundPatientReviewState.DISCHARGED);

        UUID task = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(r.getPatientId())).thenReturn(Set.of(task)); // refused for the review, not the task
        assertThatThrownBy(() -> service.acknowledgeTasks(r.getId(), Set.of(task), UUID.randomUUID())).isInstanceOf(ReviewNotResolvableException.class);

        assertThat(r.isTasksAcknowledged()).isFalse();
        verify(reviews, never()).save(any());
    }

    @Test
    void theReviewIsFirstLoadedUnderItsLockAfterCareTaskAnswered() {
        RoundPatientReview r = review(RoundPatientReviewState.PENDING);
        UUID task = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(r.getPatientId())).thenReturn(Set.of(task));

        service.acknowledgeTasks(r.getId(), Set.of(task), UUID.randomUUID());

        var order = inOrder(careTasks, reviews);
        order.verify(careTasks).getPendingTaskIds(r.getPatientId());
        order.verify(reviews).findForUpdateById(r.getId());
        order.verify(reviews).save(r);
        verify(reviews, never()).findById(any()); // an earlier load would leave a stale copy in the session
        assertThat(r.acknowledgedTaskIds()).containsExactly(task);
        assertThat(r.isTasksAcknowledged()).isTrue();
    }

    @Test
    void committingADraftSavesTheNoteAndNothingElse() {
        RoundPatientReview r = review(RoundPatientReviewState.DISCHARGED);
        Note n = draft(r.getPatientId());

        noteService.commit(n.getId(), n.getAuthorId(), r.getId());

        assertThat(n.getStatus()).isEqualTo(NoteStatus.COMMITTED);
        verify(notes).save(n);
        assertThat(r.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
        assertThat(r.getClinicalNoteId()).isNull();
        verify(reviews, never()).findById(any());
        verify(reviews, never()).save(any());
        verifyNoInteractions(outbox, roundService);
    }

    @Test
    void aNoteStillAttachesToAnOpenReviewAndIsRefusedForAResolvedOne() {
        RoundPatientReview open = review(RoundPatientReviewState.PENDING);
        Note n = draft(open.getPatientId());
        noteService.commit(n.getId(), n.getAuthorId(), open.getId());
        assertThat(open.getClinicalNoteId()).isEqualTo(n.getId());

        RoundPatientReview resolved = review(RoundPatientReviewState.RESOLVED);
        Note late = draft(resolved.getPatientId());
        assertThatThrownBy(() -> noteService.commit(late.getId(), late.getAuthorId(), resolved.getId()))
                .isInstanceOf(NoteReviewMismatchException.class);
    }

    @Test
    void aResolvedReviewCannotBeAcknowledgedAgain() {
        RoundPatientReview r = review(RoundPatientReviewState.RESOLVED);

        UUID task = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(r.getPatientId())).thenReturn(Set.of(task)); // refused for the review, not the task
        assertThatThrownBy(() -> service.acknowledgeTasks(r.getId(), Set.of(task), UUID.randomUUID())).isInstanceOf(ReviewNotResolvableException.class);

        assertThat(r.acknowledgedTaskIds()).isEmpty();
        verify(reviews, never()).save(any());
    }

    @Test
    void resolvingIsRefusedAndTellsNobody() {
        RoundPatientReview r = review(RoundPatientReviewState.DISCHARGED);
        r.setTasksAcknowledged(true);
        r.setClinicalNoteId(UUID.randomUUID());

        assertThatThrownBy(() -> service.resolve(r.getId(), UUID.randomUUID(), new ResolveReviewRequest("Stable")))
                .isInstanceOf(ReviewNotResolvableException.class);

        assertThat(r.getState()).isEqualTo(RoundPatientReviewState.DISCHARGED);
        var order = inOrder(careTasks, reviews);
        order.verify(careTasks).getPendingTaskIds(r.getPatientId()); // no lock is held during the call
        order.verify(reviews).findForUpdateById(r.getId());
        verify(reviews, never()).findById(any());
        verifyNoInteractions(outbox, roundService);
    }

    @Test
    void itIsNotCarriedForward() {
        RoundPatientReview r = review(RoundPatientReviewState.DISCHARGED);

        assertThatThrownBy(() -> service.carryForward(r.getId(), UUID.randomUUID())).isInstanceOf(ReviewNotResolvableException.class);

        verify(reviews, never()).save(any());
        verify(reviews, never()).saveAndFlush(any());
    }

    @Test
    void anEmergencySuspendsOnlyWhatTheLockedQueryReturns() {
        UUID patient = UUID.randomUUID();

        service.suspendForEmergency(patient);
        service.reopenAfterStabilization(patient);

        verify(reviews).lockByPatientIdAndState(patient, RoundPatientReviewState.PENDING);
        verify(reviews).lockByPatientIdAndState(patient, RoundPatientReviewState.SUSPENDED);
        verifyNoMoreInteractions(reviews);
    }

    @Test
    void resolvingIsRefusedAsSoonAsPatientServiceSaysDischargedEvenIfTheReviewIsStillOpen() {
        RoundPatientReview r = review(RoundPatientReviewState.PENDING);
        r.setTasksAcknowledged(true);
        r.setClinicalNoteId(UUID.randomUUID());
        when(patients.lookup(r.getPatientId())).thenReturn(TestPatients.reply("DISCHARGED", null));

        assertThatThrownBy(() -> service.resolve(r.getId(), UUID.randomUUID(), new ResolveReviewRequest("Stable")))
                .isInstanceOf(ReviewNotResolvableException.class);

        assertThat(r.getState()).isEqualTo(RoundPatientReviewState.PENDING);
        verify(reviews, never()).findForUpdateById(any());
        verifyNoInteractions(outbox);
    }

    @Test
    void resolvingIsRefusedWhenPatientServiceCannotAnswer() {
        RoundPatientReview r = review(RoundPatientReviewState.PENDING);
        r.setTasksAcknowledged(true);
        r.setClinicalNoteId(UUID.randomUUID());
        when(patients.lookup(r.getPatientId())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));

        assertThatThrownBy(() -> service.resolve(r.getId(), UUID.randomUUID(), new ResolveReviewRequest("Stable")))
                .isInstanceOf(PatientServiceUnavailableException.class);

        assertThat(r.getState()).isEqualTo(RoundPatientReviewState.PENDING);
        verifyNoInteractions(outbox);
    }

    @Test
    void theDischargeCheckIsTheLastCallBeforeTheLock() {
        RoundPatientReview r = review(RoundPatientReviewState.PENDING);
        r.setTasksAcknowledged(true);
        r.setClinicalNoteId(UUID.randomUUID());

        service.resolve(r.getId(), UUID.randomUUID(), new ResolveReviewRequest("Stable"));

        assertThat(r.getState()).isEqualTo(RoundPatientReviewState.RESOLVED);
        var order = inOrder(careTasks, patients, reviews);
        order.verify(careTasks).getPendingTaskIds(r.getPatientId());
        order.verify(patients).lookup(r.getPatientId());
        order.verify(reviews).findForUpdateById(r.getId());
    }

    @Test
    void theTransactionOpensOnlyAfterTheCallsAndHoldsTheLockTheWriteAndTheEvent() {
        RoundPatientReview r = review(RoundPatientReviewState.PENDING);

        UUID task = UUID.randomUUID();
        when(careTasks.getPendingTaskIds(r.getPatientId())).thenReturn(Set.of(task));
        service.acknowledgeTasks(r.getId(), Set.of(task), UUID.randomUUID());
        var ack = inOrder(careTasks, transactions, reviews);
        ack.verify(careTasks).getPendingTaskIds(r.getPatientId());
        ack.verify(transactions).getTransaction(any());
        ack.verify(reviews).findForUpdateById(r.getId());
        ack.verify(reviews).save(r);
        ack.verify(transactions).commit(any());

        clearInvocations(careTasks, transactions, reviews);
        r.setClinicalNoteId(UUID.randomUUID());
        r.setRoundId(UUID.randomUUID());
        service.resolve(r.getId(), UUID.randomUUID(), new ResolveReviewRequest("Stable"));
        var resolve = inOrder(careTasks, patients, transactions, reviews, outbox);
        resolve.verify(careTasks).getPendingTaskIds(r.getPatientId());
        resolve.verify(patients).lookup(r.getPatientId());
        resolve.verify(transactions).getTransaction(any());
        resolve.verify(reviews).findForUpdateById(r.getId());
        resolve.verify(outbox).save(any());
        resolve.verify(transactions).commit(any());
    }

    @Test
    void aRefusalUnderTheLockRollsBack() {
        RoundPatientReview r = review(RoundPatientReviewState.DISCHARGED);

        assertThatThrownBy(() -> service.resolve(r.getId(), UUID.randomUUID(), new ResolveReviewRequest("Stable")))
                .isInstanceOf(ReviewNotResolvableException.class);

        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
    }

    @Test
    void neitherMethodIsTransactionalItself() {
        for (var m : RoundPatientReviewService.class.getDeclaredMethods()) {
            if (!m.getName().equals("resolve") && !m.getName().equals("acknowledgeTasks")) continue;
            assertThat(m.isAnnotationPresent(jakarta.transaction.Transactional.class)).as(m.getName()).isFalse();
            assertThat(m.isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).as(m.getName()).isFalse();
        }
        assertThat(RoundPatientReviewService.class.isAnnotationPresent(jakarta.transaction.Transactional.class)).isFalse();
        assertThat(RoundPatientReviewService.class.isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isFalse();
    }
}
