package com.dayo.careround.roundservice.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.util.UUID;

// PATIENT_DISCHARGED from patient-service: close the patient's open reviews. Idempotent: a redelivery finds none open.
// Failures propagate to KafkaErrorHandlingConfig (retry, then <topic>-dlt).
@Slf4j
@Service
@RequiredArgsConstructor
public class PatientDischargedConsumer {

    private final RoundPatientReviewService reviewService;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "PATIENT_DISCHARGED", groupId = "round-service-group")
    public void handle(ConsumerRecord<String, String> record) throws JsonProcessingException {
        UUID patientId = patientIdOf(objectMapper.readTree(record.value()), record.key());
        // Always looks a second time, and again until nothing is open: if the first search waited for a round being
        // ended, the patient's review was carried into a new round that the search could not see. Each search is its own
        // transaction, so its locks are taken in id order and none are held while the next one waits.
        int closed = 0;
        for (int pass = 1, found = 0; pass <= 2 || found > 0; pass++) {
            found = reviewService.closeForDischarge(patientId);
            closed += found;
        }
        log.info("PATIENT_DISCHARGED {}: {} open review(s) closed", record.key(), closed);
    }

    static UUID patientIdOf(JsonNode event, String key) {
        JsonNode id = event == null ? null : event.get("patientPublicId");
        if (id == null || id.isNull() || id.asText().isBlank()) {
            throw new IllegalArgumentException("PATIENT_DISCHARGED " + key + " has no patientPublicId");
        }
        return UUID.fromString(id.asText()); // a malformed id is an IllegalArgumentException too: dead-lettered
    }
}
