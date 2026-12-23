package com.dayo.careround.roundservice.data.repositories;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import com.dayo.careround.roundservice.data.models.EmergencyEpisode;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EmergencyEpisodeRepository extends JpaRepository<EmergencyEpisode, UUID> {
    Optional<EmergencyEpisode> findByPatientIdAndResolvedAtIsNull(UUID patientId);
    boolean existsByPatientIdAndResolvedAtIsNull(UUID patientId);

    // Locked: a stabilization in progress is waited for, and one that comes later waits for the caller.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from EmergencyEpisode e where e.patientId in :patientIds and e.resolvedAt is null order by e.id")
    List<EmergencyEpisode> lockActiveByPatientIds(@Param("patientIds") Collection<UUID> patientIds);

    boolean existsByIdempotencyKey(String idempotencyKey);
    List<EmergencyEpisode> findByPatientId(UUID patientId);
}