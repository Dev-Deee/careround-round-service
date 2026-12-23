package com.dayo.careround.roundservice.data.repositories;

import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RoundPatientReviewRepository extends JpaRepository<RoundPatientReview, UUID> {
    List<RoundPatientReview> findByRoundId(UUID roundId);

    @Query("select r.roundId, r.state, count(r) from RoundPatientReview r where r.roundId in :roundIds group by r.roundId, r.state")
    List<Object[]> countByRoundAndState(@Param("roundIds") Collection<UUID> roundIds);
    Optional<RoundPatientReview> findByRoundIdAndPatientId(UUID roundId, UUID patientId);

    // Row lock for a read-check-write of one review. It must be the transaction's first load of that review: Hibernate
    // does not refresh an entity it already holds.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RoundPatientReview r where r.id = :id")
    Optional<RoundPatientReview> findForUpdateById(@Param("id") UUID id);

    // The id only, so that the entity is not loaded before findForUpdateById.
    @Query("select r.patientId from RoundPatientReview r where r.id = :id")
    Optional<UUID> findPatientIdById(@Param("id") UUID id);

    // Every review of the round, locked in id order (ending the round).
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RoundPatientReview r where r.roundId = :roundId order by r.id")
    List<RoundPatientReview> lockByRoundId(@Param("roundId") UUID roundId);

    // The patient's reviews in one state, locked in id order. Postgres re-checks the state once it has the lock, so a
    // review that a discharge closed meanwhile is not returned.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RoundPatientReview r where r.patientId = :patientId and r.state = :state order by r.id")
    List<RoundPatientReview> lockByPatientIdAndState(@Param("patientId") UUID patientId,
                                                     @Param("state") RoundPatientReviewState state);

    // Open reviews (PENDING or SUSPENDED) of the patient in rounds that have not completed, locked in id order.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select r from RoundPatientReview r where r.patientId = :patientId and r.state in :states
            and exists (select 1 from Round o where o.id = r.roundId
                        and o.status <> com.dayo.careround.roundservice.data.models.enums.RoundStatus.COMPLETED)
            order by r.id""")
    List<RoundPatientReview> lockOpenInUnfinishedRounds(@Param("patientId") UUID patientId,
                                                        @Param("states") Collection<RoundPatientReviewState> states);
}