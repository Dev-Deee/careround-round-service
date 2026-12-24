package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.audit.PatientAccess;
import com.dayo.careround.roundservice.audit.PatientWards;
import org.springframework.transaction.support.TransactionTemplate;
import lombok.extern.slf4j.Slf4j;
import io.grpc.StatusRuntimeException;
import com.dayo.careround.patientservice.grpc.PatientExistsResponse;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import com.dayo.careround.roundservice.exception.PatientDischargedException;
import com.dayo.careround.roundservice.exception.PatientNotFoundException;
import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.NoteAddendum;
import com.dayo.careround.roundservice.data.models.enums.NoteStatus;
import com.dayo.careround.roundservice.data.repositories.NoteAddendumRepository;
import com.dayo.careround.roundservice.data.repositories.NoteRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import com.dayo.careround.roundservice.dto.request.AddNoteAddendumRequest;
import com.dayo.careround.roundservice.dto.request.CreateNoteRequest;
import com.dayo.careround.roundservice.dto.request.UpdateNoteContentRequest;
import com.dayo.careround.roundservice.dto.response.NoteAddendumResponse;
import com.dayo.careround.roundservice.dto.response.NoteResponse;
import com.dayo.careround.roundservice.exception.NoteAlreadyCommittedException;
import com.dayo.careround.roundservice.exception.NoteNotFoundException;
import com.dayo.careround.roundservice.exception.RoundNotFoundException;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class NoteService {

    private final NoteRepository noteRepository;
    private final NoteAddendumRepository noteAddendumRepository;
    private final RoundPatientReviewService reviewService;
    private final RoundRepository roundRepository;
    private final PatientVerificationClient patientVerificationClient;
    private final EmergencyEpisodeRepository emergencyEpisodeRepository;
    private final TransactionTemplate transactionTemplate;
    private final PatientAccess access;
    private final PatientWards wards;

    // Not one transaction: patient-service is asked first and only the save needs the database.
    public NoteResponse create(UUID authorId, CreateNoteRequest request) {
        // roundId is the round's publicId (the id clients see); an unknown one is rejected rather than stored.
        if (request.roundId() != null && roundRepository.findByPublicId(request.roundId()).isEmpty()) {
            throw new RoundNotFoundException("No round with that id");
        }
        requireNoteAllowed(request);
        Note note = new Note();
        note.setPatientId(request.patientId());
        note.setContext(request.context());
        note.setAuthorId(authorId);
        note.setRoundId(request.roundId());
        note.setContent(request.content());
        note.setStatus(NoteStatus.DRAFT);

        transactionTemplate.executeWithoutResult(tx -> {
            noteRepository.save(note);
            wrote("CREATE", note);
        });
        return toResponse(note);
    }

    /** An existing note, before it is read or changed. */
    public UUID open(UUID noteId) {
        Note note = findOrThrow(noteId);
        open(note.getPatientId(), note.getContext(), wards.wardOf(note.getPatientId()));
        return note.getPatientId();
    }

    // An EMERGENCY note needs no typed reason while the emergency lasts.
    private void open(UUID patientId, NoteContext context, UUID wardId) {
        if (context == NoteContext.EMERGENCY && emergencyEpisodeRepository.existsByPatientIdAndResolvedAtIsNull(patientId)) {
            access.openForActiveEmergency(patientId, wardId);
        } else {
            access.open(patientId, wardId);
        }
    }

    private void wrote(String action, Note note) {
        access.wrote(action, "NOTE", note.getId(), note.getPatientId());
    }

    @Transactional
    public NoteResponse updateDraft(UUID noteId, UUID callerId, UpdateNoteContentRequest request) {
        Note note = findOrThrow(noteId);

        if (note.getStatus() == NoteStatus.COMMITTED) {
            throw new NoteAlreadyCommittedException("A committed note cannot be edited — add an addendum instead");
        }

        requireAuthor(note, callerId);

        note.setContent(request.content());
        noteRepository.save(note);
        wrote("UPDATE", note);
        return toResponse(note);
    }

    /**
     * Commits the note (making it immutable) and, if it belongs to a round review,
     * attaches it as that review's clinicalNoteId — one of the three RESOLVED gates.
     */
    @Transactional
    public NoteResponse commit(UUID noteId, UUID callerId, UUID reviewId) {
        Note note = findOrThrow(noteId);

        if (note.getStatus() == NoteStatus.COMMITTED) {
            throw new NoteAlreadyCommittedException("This note is already committed");
        }

        requireAuthor(note, callerId);

        note.setStatus(NoteStatus.COMMITTED);
        note.setCommittedAt(Instant.now());
        noteRepository.save(note);
        wrote("COMMIT", note);

        if (reviewId != null) {
            reviewService.attachNote(reviewId, note);
        }

        return toResponse(note);
    }

    @Transactional
    public NoteAddendumResponse addAddendum(UUID noteId, UUID authorId, AddNoteAddendumRequest request) {
        Note note = findOrThrow(noteId);

        if (note.getStatus() != NoteStatus.COMMITTED) {
            throw new NoteAlreadyCommittedException("Addenda can only be added to a committed note");
        }

        NoteAddendum addendum = new NoteAddendum();
        addendum.setNoteId(noteId);
        addendum.setAuthorId(authorId);
        addendum.setContent(request.content());
        noteAddendumRepository.save(addendum);
        access.wrote("ADD_ADDENDUM", "NOTE", noteId, note.getPatientId());

        return toAddendumResponse(addendum);
    }

    // Committed notes are visible to staff; a DRAFT only to its author (FR-1.7, FR-5.6).
    public List<NoteResponse> getByPatient(UUID patientId, UUID callerId) {
        return noteRepository.findByPatientId(patientId).stream()
                .filter(note -> note.getStatus() == NoteStatus.COMMITTED || note.getAuthorId().equals(callerId))
                .map(this::toResponse)
                .toList();
    }

    public List<NoteAddendumResponse> getAddenda(UUID noteId) {
        return noteAddendumRepository.findByNoteId(noteId).stream()
                .map(this::toAddendumResponse)
                .toList();
    }

    // New notes only. A discharged patient gets none, except EMERGENCY notes while an emergency is active. Drafts begun
    // before the discharge can still be committed and committed notes still take addenda: neither comes through here.
    // If patient-service cannot answer, the note is accepted: an outage must not stop a clinician writing.
    private void requireNoteAllowed(CreateNoteRequest request) {
        PatientExistsResponse patient;
        try {
            patient = patientVerificationClient.lookup(request.patientId());
        } catch (StatusRuntimeException e) {
            log.warn("Note for patient {} accepted WITHOUT the discharge check: patient-service did not answer ({})",
                    request.patientId(), e.getStatus().getCode());
            open(request.patientId(), request.context(), null);
            return;
        }
        if (!patient.getExists()) throw new PatientNotFoundException("No patient with id " + request.patientId() + " exists");
        open(request.patientId(), request.context(), PatientVerificationClient.lastWard(patient));
        if (!PatientVerificationClient.isDischarged(patient)) return;
        if (request.context() == NoteContext.EMERGENCY
                && emergencyEpisodeRepository.existsByPatientIdAndResolvedAtIsNull(request.patientId())) return;
        throw new PatientDischargedException("This patient has been discharged: no new note can be written"
                + " (add an addendum to a committed note instead)");
    }

    // Drafts are personal: only the author edits or commits them, even across a round hand-off (FR-1.7).
    private static void requireAuthor(Note note, UUID callerId) {
        if (!note.getAuthorId().equals(callerId)) {
            throw new AccessDeniedException("Only the author may edit or commit this draft");
        }
    }

    private Note findOrThrow(UUID noteId) {
        return noteRepository.findById(noteId)
                .orElseThrow(() -> new NoteNotFoundException("No note with that id"));
    }

    private NoteResponse toResponse(Note note) {
        return new NoteResponse(
                note.getId(), note.getPatientId(), note.getContext(), note.getAuthorId(),
                note.getRoundId(), note.getContent(), note.getStatus(),
                note.getCreatedAt(), note.isCarriedForward(), note.getCommittedAt()
        );
    }

    private NoteAddendumResponse toAddendumResponse(NoteAddendum addendum) {
        return new NoteAddendumResponse(
                addendum.getId(), addendum.getNoteId(), addendum.getAuthorId(),
                addendum.getContent(), addendum.getCreatedAt()
        );
    }
}