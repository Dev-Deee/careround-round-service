package com.dayo.careround.roundservice.data.repositories;

import com.dayo.careround.roundservice.dto.response.LatestConditionResponse;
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
    // More than one only in rounds from before 11c, when a patient could be listed twice.
    List<RoundPatientReview> findByRoundIdAndPatientId(UUID roundId, UUID patientId);

    // Row lock for a read-check-write of one review. It must be the transaction's first load of that review: Hibernate
    // does not refresh an entity it already holds.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RoundPatientReview r where r.id = :id")
    Optional<RoundPatientReview> findForUpdateById(@Param("id") UUID id);

    // The id only, so that the entity is not loaded before findForUpdateById.
    @Query("select r.patientId from RoundPatientReview r where r.id = :id")
    Optional<UUID> findPatientIdById(@Param("id") UUID id);

    @Query("select r.patientId, r.patientWardId from RoundPatientReview r where r.roundId = (select o.id from Round o where o.publicId = :round)")
    List<Object[]> findPatientsAndWards(@Param("round") UUID roundPublicId);

    // The ids only, for the same reason.
    @Query("select distinct r.patientId from RoundPatientReview r where r.roundId = :roundId and r.state in :states")
    List<UUID> findPatientIdsByRoundIdAndStateIn(@Param("roundId") UUID roundId,
                                                 @Param("states") Collection<RoundPatientReviewState> states);

    // Every review of the round, locked in id order (starting or ending the round).
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RoundPatientReview r where r.roundId = :roundId order by r.id")
    List<RoundPatientReview> lockByRoundId(@Param("roundId") UUID roundId);

    // The patient's reviews in one state, locked in id order. Postgres re-checks the state once it has the lock, so a
    // review that a discharge closed meanwhile is not returned.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RoundPatientReview r where r.patientId = :patientId and r.state = :state order by r.id")
    List<RoundPatientReview> lockByPatientIdAndState(@Param("patientId") UUID patientId,
                                                     @Param("state") RoundPatientReviewState state);

    // Open reviews (PENDING or SUSPENDED) of the patient, locked in id order. Also in a round that was ended with the
    // review still PENDING: it could otherwise be resolved after the discharge.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select r from RoundPatientReview r where r.patientId = :patientId and r.state in :states
            order by r.id""")
    List<RoundPatientReview> lockOpenByPatientId(@Param("patientId") UUID patientId,
                                                        @Param("states") Collection<RoundPatientReviewState> states);

    // Each patient's newest finished review, if it was made while they lay on this ward.
    @Query("""
            select new com.dayo.careround.roundservice.dto.response.LatestConditionResponse(r.patientId, r.statusSummary, r.reviewedAt, r.resolvedByDoctorId)
            from RoundPatientReview r join Round o on o.id = r.roundId
            where r.state = com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState.RESOLVED
            and r.patientId in :patients and coalesce(r.patientWardId, o.wardId) = :ward
            and not exists (select n.id from RoundPatientReview n where n.patientId = r.patientId
              and n.state = com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState.RESOLVED
              and (n.reviewedAt > r.reviewedAt or (n.reviewedAt = r.reviewedAt and n.id > r.id)))""")
    List<LatestConditionResponse> findLatestConditions(@Param("ward") UUID wardId, @Param("patients") Collection<UUID> patients);
}
