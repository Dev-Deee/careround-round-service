package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.data.models.OutboxEvent;
import com.dayo.careround.roundservice.data.models.enums.OutboxStatus;
import com.dayo.careround.roundservice.data.repositories.OutboxEventRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class UnconfirmedEmergencyTest {

    private final OutboxEventRepository rows = mock(OutboxEventRepository.class);
    private final EmergencyEventPublisher publisher = new EmergencyEventPublisher(rows, mock(KafkaEventSender.class), new OutboxRetryPolicy());

    @Test
    void anEmergencyKafkaHasNotConfirmedInTenSecondsIsAnErrorOnceAMinute(CapturedOutput output) {
        OutboxEvent event = new OutboxEvent();
        event.setId(UUID.randomUUID());
        event.setIdempotencyKey("emergency-declared-x");
        event.setCreatedAt(Instant.now().minusSeconds(11));
        when(rows.findUnconfirmed(any(), any(), any(), any())).thenReturn(List.of(event));
        for (int i = 0; i < 5; i++) publisher.warnOfUnconfirmed();
        assertThat(output.getOut().split("EMERGENCY NOT CONFIRMED", -1)).hasSize(2);
        ArgumentCaptor<Instant> before = ArgumentCaptor.forClass(Instant.class);
        verify(rows, times(5)).findUnconfirmed(eq(OutboxStatus.PENDING), eq("PATIENT_EMERGENCY_DECLARED"), before.capture(), any());
        assertThat(before.getValue()).isCloseTo(Instant.now().minus(Duration.ofSeconds(10)), within(Duration.ofSeconds(2)));
    }

    @Test
    void aDatabaseErrorDoesNotEndTheWatch(CapturedOutput output) {
        when(rows.findUnconfirmed(any(), any(), any(), any())).thenThrow(new IllegalStateException("away"));
        publisher.warnOfUnconfirmed();
        assertThat(output).contains("Could not check");
    }
}
