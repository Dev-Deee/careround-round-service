package com.dayo.careround.roundservice;

import com.dayo.careround.roundservice.data.models.Round;
import com.dayo.careround.roundservice.data.models.RoundPatientReview;
import com.dayo.careround.roundservice.data.models.enums.RoundPatientReviewState;
import com.dayo.careround.roundservice.data.models.enums.RoundStatus;
import com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@EnabledIfEnvironmentVariable(named = "CI", matches = "true") // migrates and writes rows: only where the database is thrown away
class RoundServiceApplicationTests {

    @Test
    void contextLoads() {
    }

    @Autowired
    private RoundRepository rounds;

    // The real query: elsewhere it is a mock.
    @Test
    void aCancelledRoundStillCountsAsNeverStarted() {
        assertThat(neverStarted(RoundStatus.SCHEDULED, Instant.now(), null)).isTrue();
        assertThat(neverStarted(RoundStatus.COMPLETED, Instant.now(), null)).isTrue(); // cancelled before it began
        assertThat(neverStarted(RoundStatus.IN_PROGRESS, Instant.now(), Instant.now())).isFalse();
        assertThat(neverStarted(RoundStatus.COMPLETED, Instant.now(), Instant.now())).isFalse();
        assertThat(neverStarted(RoundStatus.IN_PROGRESS, null, null)).isFalse(); // a round from before there was a start time
    }

    @Autowired
    private RoundPatientReviewRepository reviews;

    // Also a real query: the newest finished review of each patient, and only on the ward it was made on.
    @Test
    void theLatestConditionIsTheNewestFinishedReviewOfAPatient() {
        UUID ward = UUID.randomUUID(), other = UUID.randomUUID(), improved = UUID.randomUUID(), moved = UUID.randomUUID();
        Round round = new Round();
        round.setWardId(ward);
        round.setStatus(RoundStatus.COMPLETED);
        round = rounds.saveAndFlush(round);
        Instant now = Instant.now();
        List<RoundPatientReview> rows = List.of(
                review(round, improved, null, "Critical", now.minusSeconds(60)), // from before the ward was kept: the round's
                review(round, improved, ward, "Improving", now),
                review(round, moved, ward, "Stable", now.minusSeconds(60)),
                review(round, moved, other, "Needs attention", now));
        RoundPatientReview open = review(round, improved, ward, "Critical", now.plusSeconds(60));
        open.setState(RoundPatientReviewState.PENDING);
        reviews.saveAndFlush(open);
        try {
            assertThat(reviews.findLatestConditions(ward, List.of(improved, moved))).singleElement().satisfies(c -> {
                assertThat(c.patientId()).isEqualTo(improved);
                assertThat(c.statusSummary()).isEqualTo("Improving");
            });
            assertThat(reviews.findLatestConditions(other, List.of(improved, moved))).singleElement().satisfies(c -> assertThat(c.patientId()).isEqualTo(moved));
            assertThat(reviews.findLatestConditions(ward, List.of(moved))).isEmpty();
        } finally {
            reviews.delete(open);
            reviews.deleteAll(rows);
            rounds.delete(round);
        }
    }

    private RoundPatientReview review(Round round, UUID patient, UUID ward, String status, Instant at) {
        RoundPatientReview r = new RoundPatientReview();
        r.setRoundId(round.getId());
        r.setPatientId(patient);
        r.setPatientWardId(ward);
        r.setState(RoundPatientReviewState.RESOLVED);
        r.setStatusSummary(status);
        r.setReviewedAt(at);
        return reviews.saveAndFlush(r);
    }

    private boolean neverStarted(RoundStatus status, Instant scheduledFor, Instant startedAt) {
        Round round = new Round();
        round.setWardId(UUID.randomUUID());
        round.setStatus(status);
        round.setScheduledFor(scheduledFor);
        round.setStartedAt(startedAt);
        UUID id = rounds.saveAndFlush(round).getId();
        try {
            return rounds.neverStarted(id);
        } finally {
            rounds.deleteById(id);
        }
    }

}
