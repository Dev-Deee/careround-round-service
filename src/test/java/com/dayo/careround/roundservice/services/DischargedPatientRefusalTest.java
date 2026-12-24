package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.TestPatients;
import com.dayo.careround.roundservice.data.models.EmergencyEpisode;
import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import com.dayo.careround.roundservice.data.models.enums.NoteStatus;
import com.dayo.careround.roundservice.data.repositories.*;
import com.dayo.careround.roundservice.dto.request.*;
import com.dayo.careround.roundservice.exception.PatientDischargedException;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import com.dayo.careround.roundservice.grpc.WardVerificationClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** New rounds, notes and emergencies for a discharged patient, and what stays allowed. */
class DischargedPatientRefusalTest {

    private final NoteRepository notes = mock(NoteRepository.class);
    private final NoteAddendumRepository addenda = mock(NoteAddendumRepository.class);
    private final EmergencyEpisodeRepository episodes = mock(EmergencyEpisodeRepository.class);
    private final RoundPatientReviewRepository reviews = mock(RoundPatientReviewRepository.class);
    private final RoundRepository rounds = mock(RoundRepository.class);
    private final RoundPatientReviewService reviewService = mock(RoundPatientReviewService.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final UUID patient = UUID.randomUUID(), doctor = UUID.randomUUID();

    private NoteService noteService(PatientVerificationClient patients) {
        return new NoteService(notes, addenda, reviewService, rounds, patients, episodes, com.dayo.careround.roundservice.TestTransactions.direct(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class), mock(com.dayo.careround.roundservice.audit.PatientWards.class));
    }

    private EmergencyEpisodeService emergencies(PatientVerificationClient patients) {
        return new EmergencyEpisodeService(episodes, reviewService, outbox, new ObjectMapper(), patients, mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    }

    private CreateNoteRequest request(NoteContext context) {
        return new CreateNoteRequest(patient, context, null, "text");
    }

    @Test
    void aNewNoteIsRefusedInEveryContextWithoutAnActiveEmergency() {
        for (NoteContext context : NoteContext.values()) {
            assertThatThrownBy(() -> noteService(TestPatients.discharged()).create(doctor, request(context)))
                    .isInstanceOf(PatientDischargedException.class);
        }
        verifyNoInteractions(notes);
    }

    @Test
    void onlyAnEmergencyNoteIsAllowedWhileAnEmergencyIsActive() {
        when(episodes.existsByPatientIdAndResolvedAtIsNull(patient)).thenReturn(true);
        NoteService service = noteService(TestPatients.discharged());

        assertThat(service.create(doctor, request(NoteContext.EMERGENCY)).status()).isEqualTo(NoteStatus.DRAFT);

        assertThatThrownBy(() -> service.create(doctor, request(NoteContext.ROUND))).isInstanceOf(PatientDischargedException.class);
        assertThatThrownBy(() -> service.create(doctor, request(NoteContext.DISCHARGE))).isInstanceOf(PatientDischargedException.class);
        verify(notes, times(1)).save(any());
    }

    @Test
    void nobodyWritesANoteForAPatientWhoDoesNotExist() {
        PatientVerificationClient unknown = mock(PatientVerificationClient.class);
        when(unknown.lookup(any())).thenReturn(com.dayo.careround.patientservice.grpc.PatientExistsResponse.newBuilder().setExists(false).build());
        for (NoteContext context : NoteContext.values()) {
            assertThatThrownBy(() -> noteService(unknown).create(doctor, request(context)))
                    .isInstanceOf(com.dayo.careround.roundservice.exception.PatientNotFoundException.class);
        }
        verifyNoInteractions(notes);
    }

    @Test
    void aNoteIsAcceptedForAnAdmittedPatientAndWhenPatientServiceIsDown() {
        noteService(TestPatients.admitted()).create(doctor, request(NoteContext.ROUND));
        noteService(TestPatients.down()).create(doctor, request(NoteContext.ROUND));

        verify(notes, times(2)).save(any());
    }

    @Test
    void addendaAndDraftsBegunBeforeTheDischargeNeedNoCheck() {
        PatientVerificationClient discharged = TestPatients.discharged();
        Note dischargeNote = note(NoteContext.DISCHARGE, NoteStatus.COMMITTED);
        Note draft = note(NoteContext.ROUND, NoteStatus.DRAFT);
        NoteService service = noteService(discharged);

        assertThat(service.addAddendum(dischargeNote.getId(), doctor, new AddNoteAddendumRequest("late result")).content()).isEqualTo("late result");
        assertThat(service.commit(draft.getId(), doctor, null).status()).isEqualTo(NoteStatus.COMMITTED);

        verify(addenda).save(any());
        verifyNoInteractions(discharged);
    }

    private Note note(NoteContext context, NoteStatus status) {
        Note n = new Note();
        n.setId(UUID.randomUUID());
        n.setPatientId(patient);
        n.setAuthorId(doctor);
        n.setContext(context);
        n.setStatus(status);
        when(notes.findById(n.getId())).thenReturn(Optional.of(n));
        return n;
    }

    @Test
    void aNewEmergencyIsRefusedOnlyWhenTheDischargeIsConfirmed() {
        assertThatThrownBy(() -> emergencies(TestPatients.discharged()).declare(doctor, new DeclareEmergencyRequest(patient, "a")))
                .isInstanceOf(PatientDischargedException.class);
        verify(episodes, never()).saveAndFlush(any());

        when(episodes.saveAndFlush(any())).thenAnswer(i -> withId(i.getArgument(0)));
        emergencies(TestPatients.down()).declare(doctor, new DeclareEmergencyRequest(patient, "b"));
        emergencies(TestPatients.admitted()).declare(doctor, new DeclareEmergencyRequest(patient, "c"));
        verify(episodes, times(2)).saveAndFlush(any());
    }

    private static EmergencyEpisode withId(EmergencyEpisode e) {
        e.setId(UUID.randomUUID());
        if (e.getDeclaredAt() == null) e.setDeclaredAt(Instant.now());
        return e;
    }

    @Test
    void stabilizingNeverAsksForTheDischargeStatus() {
        PatientVerificationClient discharged = TestPatients.discharged();
        EmergencyEpisode active = withId(new EmergencyEpisode());
        active.setPatientId(patient);
        active.setDeclaredBy(doctor);
        when(episodes.findById(active.getId())).thenReturn(Optional.of(active));
        when(episodes.findPatientIdById(active.getId())).thenReturn(Optional.of(active.getPatientId()));

        assertThat(emergencies(discharged).resolve(active.getId(), doctor).resolvedAt()).isNotNull();

        verifyNoInteractions(discharged);
    }

    @Test
    void aRoundLeavesDischargedPatientsOutAndNamesThem() {
        UUID admitted = UUID.randomUUID();
        PatientVerificationClient patients = mock(PatientVerificationClient.class);
        when(patients.lookup(patient)).thenReturn(TestPatients.reply("DISCHARGED", null));
        when(patients.lookup(admitted)).thenReturn(TestPatients.reply("ADMITTED", UUID.randomUUID()));

        var response = roundService(patients).create(new CreateRoundRequest(UUID.randomUUID(), List.of(patient, admitted), null), doctor, "DOCTOR");

        ArgumentCaptor<RoundPatientReview> saved = ArgumentCaptor.forClass(RoundPatientReview.class);
        verify(reviews).save(saved.capture());
        assertThat(saved.getValue().getPatientId()).isEqualTo(admitted);
        assertThat(response.excludedPatientIds()).containsExactly(patient);
    }

    @Test
    void aRoundWithOnlyDischargedPatientsIsRefused() {
        assertThatThrownBy(() -> roundService(TestPatients.discharged())
                .create(new CreateRoundRequest(UUID.randomUUID(), List.of(patient), null), doctor, "DOCTOR"))
                .isInstanceOf(PatientDischargedException.class);
        verify(rounds, never()).save(any());
    }

    private RoundService roundService(PatientVerificationClient patients) {
        WardVerificationClient wards = mock(WardVerificationClient.class);
        when(wards.wardExists(any())).thenReturn(true);
        when(rounds.save(any())).thenAnswer(i -> { ((com.dayo.careround.roundservice.data.models.Round) i.getArgument(0)).setId(UUID.randomUUID()); return i.getArgument(0); });
        return new RoundService(rounds, reviews, patients, wards, mock(EmergencyEpisodeRepository.class), mock(com.dayo.careround.roundservice.audit.PatientAccess.class));
    }

    @Test
    void anEmergencyThatCannotBeAnnouncedIsNotDeclared() { // the exception rolls the declaration back
        when(outbox.save(any())).thenThrow(new IllegalStateException("database"));
        assertThatThrownBy(() -> emergencies(TestPatients.admitted()).declare(doctor, new DeclareEmergencyRequest(patient, "d")))
                .isInstanceOf(IllegalStateException.class);
    }
}
