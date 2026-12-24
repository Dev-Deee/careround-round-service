package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import com.dayo.careround.roundservice.data.models.enums.NoteStatus;
import com.dayo.careround.roundservice.data.repositories.NoteAddendumRepository;
import com.dayo.careround.roundservice.data.repositories.NoteRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class NoteCommitTest {

    @Test
    void committingRecordsTheCommitTime() {
        NoteRepository notes = mock(NoteRepository.class);
        Note note = new Note();
        note.setId(UUID.randomUUID());
        note.setAuthorId(UUID.randomUUID());
        note.setPatientId(UUID.randomUUID());
        note.setContext(NoteContext.DISCHARGE);
        note.setContent("x");
        when(notes.findById(note.getId())).thenReturn(Optional.of(note));
        Instant before = Instant.now();

        var r = new NoteService(notes, mock(NoteAddendumRepository.class), mock(RoundPatientReviewService.class), mock(RoundRepository.class),
                com.dayo.careround.roundservice.TestPatients.admitted(), mock(com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository.class), com.dayo.careround.roundservice.TestTransactions.direct(), mock(com.dayo.careround.roundservice.audit.PatientAccess.class), mock(com.dayo.careround.roundservice.audit.PatientWards.class))
                .commit(note.getId(), note.getAuthorId(), null);

        assertThat(note.getStatus()).isEqualTo(NoteStatus.COMMITTED);
        assertThat(note.getCommittedAt()).isNotNull().isAfterOrEqualTo(before);
        assertThat(r.committedAt()).isEqualTo(note.getCommittedAt());
    }
}
