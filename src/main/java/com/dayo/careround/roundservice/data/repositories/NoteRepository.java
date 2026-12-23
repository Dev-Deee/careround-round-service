package com.dayo.careround.roundservice.data.repositories;

import com.dayo.careround.roundservice.data.models.Note;
import com.dayo.careround.roundservice.data.models.enums.NoteContext;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

import java.util.List;
import java.util.UUID;

public interface NoteRepository extends JpaRepository<Note, UUID> {
    List<Note> findByPatientId(UUID patientId);

    // The discharge gate (FR-4.1): COMMITTED notes of the given context for this patient, committed at or after since,
    // newest first. Notes committed before Phase 10c have no committedAt; their createdAt stands in.
    @Query("""
            select n from Note n where n.patientId = :patientId and n.context = :context
            and n.status = com.dayo.careround.roundservice.data.models.enums.NoteStatus.COMMITTED
            and coalesce(n.committedAt, n.createdAt) >= :since
            order by coalesce(n.committedAt, n.createdAt) desc""")
    List<Note> findCommittedSince(@Param("patientId") UUID patientId, @Param("context") NoteContext context,
                                  @Param("since") Instant since, Pageable page);
}