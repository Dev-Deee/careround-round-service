package com.dayo.careround.roundservice.data.repositories;

import com.dayo.careround.roundservice.data.models.Round;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.Optional;
import java.util.UUID;

public interface RoundRepository extends JpaRepository<Round, UUID>, JpaSpecificationExecutor<Round> {
    Optional<Round> findByPublicId(UUID publicId);

    // Serialises completion re-checks of one round, so two reviews closing at once cannot both miss the other.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Round r where r.id = :id")
    Optional<Round> findForUpdateById(@Param("id") UUID id);

    // A scheduled round that nobody started, also when it was cancelled since. The entity is not loaded, so that
    // findForUpdateById stays the first load. (startedAt alone does not tell: it is null on old rounds.)
    @Query("select count(r) > 0 from Round r where r.id = :id and r.scheduledFor is not null and r.startedAt is null")
    boolean neverStarted(@Param("id") UUID id);

    // Ids only, so that the entity is not loaded before findForUpdateById.
    interface RoundKey {
        UUID getId();
        UUID getWardId();
    }

    @Query("select r.id as id, r.wardId as wardId from Round r where r.publicId = :publicId")
    Optional<RoundKey> findKeyByPublicId(@Param("publicId") UUID publicId);
}
