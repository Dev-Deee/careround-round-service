package com.dayo.careround.roundservice.grpc;

import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.data.repositories.NoteRepository;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import net.devh.boot.grpc.server.service.GrpcService;
import org.springframework.data.domain.PageRequest;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

/**
 * patient-service's discharge gate (FR-4.1). Only a COMMITTED note with context DISCHARGE for this patient, committed
 * at or after the admission start, counts: never a draft, a note of another context or of another patient. Notes are
 * created and committed only by DOCTORs (NoteController), so every committed note has a doctor as author.
 * Also reports an active emergency, which makes the patient EMERGENCY rather than RECOVERY.
 */
@GrpcService
@RequiredArgsConstructor
public class DischargeNoteGrpcService extends DischargeNoteServiceGrpc.DischargeNoteServiceImplBase {

    private final NoteRepository noteRepository;
    private final EmergencyEpisodeRepository emergencyEpisodeRepository;

    @Override
    public void hasCommittedDischargeNote(DischargeNoteRequest request, StreamObserver<DischargeNoteResponse> responseObserver) {
        UUID patientId;
        Instant since;
        try {
            patientId = UUID.fromString(request.getPatientId());
            since = request.getSince().isEmpty() ? Instant.EPOCH : Instant.parse(request.getSince());
        } catch (IllegalArgumentException | DateTimeParseException e) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("patient_id must be a UUID and since an ISO-8601 instant")
                    .asRuntimeException());
            return;
        }

        List<Note> notes = noteRepository.findCommittedSince(patientId, NoteContext.DISCHARGE, since, PageRequest.of(0, 1));
        DischargeNoteResponse.Builder reply = DischargeNoteResponse.newBuilder()
                .setActiveEmergency(emergencyEpisodeRepository.existsByPatientIdAndResolvedAtIsNull(patientId));
        if (!notes.isEmpty()) {
            Note note = notes.get(0);
            Instant committedAt = note.getCommittedAt() != null ? note.getCommittedAt() : note.getCreatedAt();
            reply.setFound(true).setNoteId(note.getId().toString()).setCommittedAt(committedAt.toString());
        }
        responseObserver.onNext(reply.build());
        responseObserver.onCompleted();
    }
}
