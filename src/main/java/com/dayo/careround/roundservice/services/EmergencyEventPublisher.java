package com.dayo.careround.roundservice.services;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.dayo.careround.roundservice.data.models.OutboxEvent;
import com.dayo.careround.roundservice.data.models.enums.OutboxStatus;
import com.dayo.careround.roundservice.data.repositories.OutboxEventRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Declared emergencies have their own thread and their own query: they never wait behind other events, a slow topic or the
 * circuit breaker, and are never given up on. Everything else goes through OutboxEventPublisher.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmergencyEventPublisher {

    public static final String TOPIC = "PATIENT_EMERGENCY_DECLARED";
    private static final int BATCH_SIZE = 100;
    private static final long REJECTED_RETRY_SECONDS = 60;
    private static final long ODD_RETRY_SECONDS = 5;
    private static final long CONFIRM_SECONDS = 10;
    private static final long WARN_AGAIN_SECONDS = 60;

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaEventSender kafkaEventSender;
    private final OutboxRetryPolicy retryPolicy;
    // Not Spring's scheduler: that has one thread, which a send to a silent broker blocks.
    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "emergency-outbox");
        t.setDaemon(true);
        return t;
    });

    // On its own as well: a send to a silent broker is exactly when the warning is due.
    private final ScheduledExecutorService watch = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "emergency-watch");
        t.setDaemon(true);
        return t;
    });
    private final Map<UUID, Instant> warned = new HashMap<>(); // only that thread uses it

    @PostConstruct
    void start() {
        thread.scheduleWithFixedDelay(this::poll, 1, 1, TimeUnit.SECONDS);
        watch.scheduleWithFixedDelay(this::warnOfUnconfirmed, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        thread.shutdownNow();
        watch.shutdownNow();
    }

    void poll() {
        try {
            sendDue();
        } catch (Throwable e) { // anything that escapes, also an Error, would end the schedule for good without a word
            log.error("Declared emergencies could not be sent, trying again: {}", e.toString());
        }
    }

    private void sendDue() {
        for (OutboxEvent event : outboxEventRepository.findDueOfType(OutboxStatus.PENDING, Instant.now(), TOPIC, PageRequest.of(0, BATCH_SIZE))) {
            KafkaEventSender.Result result = send(event);
            boolean kafkaDown = false;
            if (result == KafkaEventSender.Result.UNAVAILABLE) {
                kafkaDown = !kafkaEventSender.pingHealthCheck();
                if (!kafkaDown) result = send(event); // Kafka may have come back just now
            }
            if (result == KafkaEventSender.Result.SENT) {
                retryPolicy.recordSuccess(event);
            } else {
                retryPolicy.recordFailure(event); // stays PENDING
            }
            if (result == KafkaEventSender.Result.REJECTED) { // out of the way of the next emergency, but not given up
                event.setNextRetryAt(Instant.now().plusSeconds(REJECTED_RETRY_SECONDS));
                log.error("Kafka refused declared emergency {}: the ward is NOT alerted. Trying again in {} s", event.getIdempotencyKey(), REJECTED_RETRY_SECONDS);
            }
            if (result == KafkaEventSender.Result.UNAVAILABLE && !kafkaDown) { // only this one fails: the next emergency goes first
                event.setNextRetryAt(Instant.now().plusSeconds(ODD_RETRY_SECONDS));
                log.error("Declared emergency {} fails while Kafka answers: the ward is NOT alerted yet", event.getIdempotencyKey());
            }
            outboxEventRepository.save(event);
            // Each further failure would cost a new emergency about twenty seconds. In a second the untried ones are read first.
            if (result == KafkaEventSender.Result.UNAVAILABLE) return;
        }
    }

    /** Ten seconds after it was declared an emergency has to be with Kafka. If not, somebody must know: at once, then every minute. */
    void warnOfUnconfirmed() {
        try {
            Instant now = Instant.now();
            List<OutboxEvent> waiting = outboxEventRepository.findUnconfirmed(OutboxStatus.PENDING, TOPIC, now.minusSeconds(CONFIRM_SECONDS), PageRequest.of(0, BATCH_SIZE));
            warned.keySet().retainAll(waiting.stream().map(OutboxEvent::getId).toList());
            for (OutboxEvent event : waiting) {
                Instant last = warned.get(event.getId());
                if (last != null && last.plusSeconds(WARN_AGAIN_SECONDS).isAfter(now)) continue;
                warned.put(event.getId(), now);
                log.error("EMERGENCY NOT CONFIRMED: Kafka has not confirmed {} after {} s. The ward may NOT have been alerted: tell them directly",
                        event.getIdempotencyKey(), Duration.between(event.getCreatedAt(), now).toSeconds());
            }
        } catch (Throwable e) { // would end the schedule for good
            log.error("Could not check whether declared emergencies reached Kafka: {}", e.toString());
        }
    }

    private KafkaEventSender.Result send(OutboxEvent event) {
        return kafkaEventSender.send(TOPIC, event.getIdempotencyKey(), event.getPayload());
    }
}
