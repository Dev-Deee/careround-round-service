package com.dayo.careround.roundservice;

import com.dayo.careround.roundservice.data.models.Round;
import com.dayo.careround.roundservice.data.models.enums.RoundStatus;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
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
