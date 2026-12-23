package com.dayo.careround.roundservice.grpc;

import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import com.dayo.careround.roundservice.data.models.enums.NoteStatus;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.data.repositories.NoteRepository;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DischargeNoteGrpcServiceTest {

    private final NoteRepository notes = mock(NoteRepository.class);
    private final EmergencyEpisodeRepository episodes = mock(EmergencyEpisodeRepository.class);
    private final DischargeNoteGrpcService service = new DischargeNoteGrpcService(notes, episodes);
    private final UUID patient = UUID.randomUUID();

    @SuppressWarnings("unchecked")
    private DischargeNoteResponse call(String since) {
        StreamObserver<DischargeNoteResponse> observer = mock(StreamObserver.class);
        service.hasCommittedDischargeNote(DischargeNoteRequest.newBuilder().setPatientId(patient.toString()).setSince(since).build(), observer);
        ArgumentCaptor<DischargeNoteResponse> reply = ArgumentCaptor.forClass(DischargeNoteResponse.class);
        verify(observer).onNext(reply.capture());
        verify(observer).onCompleted();
        return reply.getValue();
    }

    private Note note(Instant committedAt) {
        Note n = new Note();
        n.setId(UUID.randomUUID());
        n.setPatientId(patient);
        n.setContext(NoteContext.DISCHARGE);
        n.setStatus(NoteStatus.COMMITTED);
        n.setCommittedAt(committedAt);
        return n;
    }

    @Test
    void asksForCommittedDischargeNotesOfThisPatientSinceTheAdmission() {
        Instant since = Instant.parse("2026-12-20T08:00:00Z");
        Note n = note(Instant.parse("2026-12-21T09:00:00Z"));
        when(notes.findCommittedSince(eq(patient), eq(NoteContext.DISCHARGE), eq(since), any())).thenReturn(List.of(n));

        DischargeNoteResponse r = call(since.toString());

        assertThat(r.getFound()).isTrue();
        assertThat(r.getNoteId()).isEqualTo(n.getId().toString());
        assertThat(r.getCommittedAt()).isEqualTo("2026-12-21T09:00:00Z");
        assertThat(r.getActiveEmergency()).isFalse();
    }

    @Test
    void noNoteIsNotFound() {
        when(notes.findCommittedSince(any(), any(), any(), any())).thenReturn(List.of());
        DischargeNoteResponse r = call("");
        assertThat(r.getFound()).isFalse();
        assertThat(r.getNoteId()).isEmpty();
        verify(notes).findCommittedSince(eq(patient), eq(NoteContext.DISCHARGE), eq(Instant.EPOCH), any());
    }

    @Test
    void aNoteFromBefore10cUsesItsCreationTime() {
        Note n = note(null);
        n.setCreatedAt(Instant.parse("2026-01-01T00:00:00Z"));
        when(notes.findCommittedSince(any(), any(), any(), any())).thenReturn(List.of(n));
        assertThat(call("").getCommittedAt()).isEqualTo("2026-01-01T00:00:00Z");
    }

    @Test
    void reportsAnActiveEmergency() {
        when(notes.findCommittedSince(any(), any(), any(), any())).thenReturn(List.of());
        when(episodes.existsByPatientIdAndResolvedAtIsNull(patient)).thenReturn(true);
        assertThat(call("").getActiveEmergency()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void aMalformedRequestIsInvalidArgument() {
        StreamObserver<DischargeNoteResponse> observer = mock(StreamObserver.class);
        service.hasCommittedDischargeNote(DischargeNoteRequest.newBuilder().setPatientId("nope").build(), observer);
        ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(error.capture());
        assertThat(((StatusRuntimeException) error.getValue()).getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        verifyNoInteractions(notes);
    }
}
