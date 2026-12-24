package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.TestPatients;
import com.dayo.careround.roundservice.TestTransactions;
import com.dayo.careround.roundservice.audit.PatientAccess;
import com.dayo.careround.roundservice.audit.PatientWards;
import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import com.dayo.careround.roundservice.data.repositories.*;
import com.dayo.careround.roundservice.dto.request.CreateNoteRequest;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 11b: an EMERGENCY note needs no typed reason, but only while the emergency lasts. */
class EmergencyNoteReasonTest {

    private final NoteRepository notes = mock(NoteRepository.class);
    private final EmergencyEpisodeRepository episodes = mock(EmergencyEpisodeRepository.class);
    private final PatientAccess access = mock(PatientAccess.class);
    private final PatientWards wards = mock(PatientWards.class);
    private final PatientVerificationClient patients = mock(PatientVerificationClient.class);
    private final NoteService service = new NoteService(notes, mock(NoteAddendumRepository.class), mock(RoundPatientReviewService.class),
            mock(RoundRepository.class), patients, episodes, TestTransactions.direct(), access, wards);
    private final UUID patient = UUID.randomUUID(), ward = UUID.randomUUID();

    private void expect(NoteContext context, boolean active, boolean withoutReason) {
        clearInvocations(access);
        when(episodes.existsByPatientIdAndResolvedAtIsNull(patient)).thenReturn(active);
        when(patients.lookup(patient)).thenReturn(TestPatients.reply("ADMITTED", ward));
        when(wards.wardOf(patient)).thenReturn(ward);
        Note note = new Note();
        note.setId(UUID.randomUUID());
        note.setPatientId(patient);
        note.setContext(context);
        when(notes.findById(note.getId())).thenReturn(Optional.of(note));

        service.create(UUID.randomUUID(), new CreateNoteRequest(patient, context, null, "text"));
        service.open(note.getId());
        verify(access, times(withoutReason ? 2 : 0)).openForActiveEmergency(patient, ward);
        verify(access, times(withoutReason ? 0 : 2)).open(patient, ward);
        verify(access).wrote(eq("CREATE"), eq("NOTE"), any(), eq(patient));
    }

    @Test
    void onlyAnEmergencyNoteDuringTheEmergency() {
        expect(NoteContext.EMERGENCY, true, true);
        expect(NoteContext.EMERGENCY, false, false);
        expect(NoteContext.ROUND, true, false);
    }
}
