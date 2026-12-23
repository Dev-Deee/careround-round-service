package com.dayo.careround.roundservice.data.repositories;

import com.dayo.careround.roundservice.data.models.*;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

// Building the repositories validates every @Query and derived query against the entities. No database is contacted.
class RepositoryQueriesTest {

    @Test
    void roundQueriesAreValid() {
        Configuration cfg = new Configuration().addAnnotatedClass(Note.class).addAnnotatedClass(NoteAddendum.class)
                .addAnnotatedClass(Round.class).addAnnotatedClass(RoundPatientReview.class)
                .addAnnotatedClass(EmergencyEpisode.class).addAnnotatedClass(OutboxEvent.class)
                .setProperty("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect")
                .setProperty("hibernate.boot.allow_jdbc_metadata_access", "false");
        try (SessionFactory sf = cfg.buildSessionFactory(); var em = sf.createEntityManager()) {
            JpaRepositoryFactory factory = new JpaRepositoryFactory(em);
            for (Class<?> repo : new Class<?>[]{NoteRepository.class, NoteAddendumRepository.class, RoundRepository.class,
                    RoundPatientReviewRepository.class, EmergencyEpisodeRepository.class, OutboxEventRepository.class}) {
                assertThatCode(() -> factory.getRepository(repo)).as(repo.getSimpleName()).doesNotThrowAnyException();
            }
        }
    }

    @Test
    void theLockingQueriesLockInIdOrder() {
        for (var m : java.util.stream.Stream.of(RoundRepository.class, RoundPatientReviewRepository.class, EmergencyEpisodeRepository.class)
                .flatMap(c -> java.util.Arrays.stream(c.getDeclaredMethods()))
                .filter(m -> !m.getName().equals("lockPatient")) // an advisory lock, not a row lock
                .filter(m -> m.getName().startsWith("lock") || m.getName().startsWith("findForUpdate")).toList()) {
            assertThat(m.getAnnotation(org.springframework.data.jpa.repository.Lock.class)).as(m.getName()).isNotNull()
                    .extracting(l -> l.value()).isEqualTo(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            if (java.util.List.class.equals(m.getReturnType())) {
                assertThat(m.getAnnotation(org.springframework.data.jpa.repository.Query.class).value()).as(m.getName()).containsPattern("order by [re]\\.id");
                assertThat(m.getAnnotation(org.springframework.data.jpa.repository.Query.class).value()).as(m.getName()).doesNotContain("Round o");
            }
        }
    }
}
