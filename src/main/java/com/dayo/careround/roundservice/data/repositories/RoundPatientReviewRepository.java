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
    List<RoundPatientReview> findByPatientIdAndState(UUID patientId, RoundPatientReviewState state);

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