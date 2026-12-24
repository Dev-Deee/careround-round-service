package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.data.models.OutboxEvent;
import com.dayo.careround.roundservice.data.models.enums.OutboxStatus;
import com.dayo.careround.roundservice.data.repositories.OutboxEventRepository;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** An outbox row is SENT only when the broker has confirmed it, and a Kafka outage never strands one. */
class OutboxDeliveryTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private final OutboxEventRepository rows = mock(OutboxEventRepository.class);
    private final KafkaEventSender sender = new KafkaEventSender(kafka);
    private final OutboxEventPublisher publisher = new OutboxEventPublisher(rows, sender, new OutboxRetryPolicy(), new OutboxCircuitBreaker(sender));

    private OutboxEvent row(String key) {
        OutboxEvent e = new OutboxEvent();
        e.setEventType("T");
        e.setIdempotencyKey(key);
        e.setPayload("{}");
        e.setStatus(OutboxStatus.PENDING);
        e.setAttempts(0);
        e.setNextRetryAt(Instant.now());
        return e;
    }

    // Behaves as the query does: status, due time, held topics, order and page size.
    private void pending(OutboxEvent... events) {
        when(rows.findDue(any(), any(), any(), any())).thenAnswer(i -> {
            assertThat(i.<java.util.Collection<String>>getArgument(2)).isNotEmpty();
            return java.util.Arrays.stream(events).filter(e -> e.getStatus() == i.getArgument(0))
                    .filter(e -> !e.getNextRetryAt().isAfter(i.getArgument(1)))
                    .filter(e -> !i.<java.util.Collection<String>>getArgument(2).contains(e.getEventType()))
                    .limit(i.<org.springframework.data.domain.Pageable>getArgument(3).getPageSize()).toList();
        });
    }

    private static CompletableFuture<SendResult<String, String>> failed(Exception e) {
        return CompletableFuture.failedFuture(e);
    }

    @Test
    void aQueuedEventIsNotSentUntilTheBrokerConfirms() throws Exception {
        OutboxEvent e = row("a");
        pending(e);
        CompletableFuture<SendResult<String, String>> ack = new CompletableFuture<>();
        when(kafka.send("T", "a", "{}")).thenReturn(ack);

        Thread poll = new Thread(publisher::processPendingEvents);
        poll.start();
        verify(kafka, timeout(2000)).send("T", "a", "{}");
        poll.join(200);
        assertThat(poll.isAlive()).isTrue();
        assertThat(e.getStatus()).isEqualTo(OutboxStatus.PENDING);
        verify(rows, never()).save(any());

        ack.complete(null);
        poll.join(2000);
        assertThat(e.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    private void kafkaDown() {
        when(kafka.send(any(), any(), any())).thenAnswer(i -> failed(new TimeoutException("no broker")));
        when(kafka.send(any(), any())).thenAnswer(i -> failed(new TimeoutException("no broker")));
    }

    @Test
    void anOutageOfAnyLengthKeepsTheEventPendingAndFirstInLine() {
        OutboxEvent e = row("a");
        Instant due = e.getNextRetryAt();
        pending(e);
        kafkaDown();
        for (int i = 0; i < 9; i++) publisher.processPendingEvents(); // the circuit opens at 10

        assertThat(e.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(e.getAttempts()).isEqualTo(9);
        assertThat(e.getNextRetryAt()).isEqualTo(due);
    }

    @Test
    void theBatchStopsAtTheFirstUnreachableBrokerAndLosesNothing() {
        OutboxEvent a = row("a"), b = row("b");
        pending(a, b);
        kafkaDown();
        publisher.processPendingEvents();

        verify(kafka, times(1)).send(any(), any(), any());
        assertThat(List.of(a.getStatus(), b.getStatus())).containsOnly(OutboxStatus.PENDING);
        assertThat(b.getAttempts()).isZero();
    }

    private static OutboxEvent of(OutboxEvent e, String topic) {
        e.setEventType(topic);
        return e;
    }

    private static CompletableFuture<SendResult<String, String>> ok() {
        return CompletableFuture.completedFuture(null);
    }

    @Test
    void oneTopicThatFailsHoldsUpOnlyItselfHoweverManyEventsItHas() {
        OutboxEvent[] all = new OutboxEvent[151];
        for (int i = 0; i < 150; i++) all[i] = row("bad-" + i);
        all[150] = of(row("other"), "OTHER");
        pending(all);
        when(kafka.send(eq("T"), any(), any())).thenAnswer(i -> failed(new TimeoutException("Topic T not present in metadata")));
        when(kafka.send("OTHER", "other", "{}")).thenReturn(ok());
        when(kafka.send("health-check", "ping")).thenReturn(ok());
        for (int i = 0; i < 20; i++) publisher.processPendingEvents();

        assertThat(all[150].getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(kafka, times(2)).send(eq("T"), any(), any()); // the first event, twice, then the whole topic waits
        assertThat(all[0].getStatus()).isEqualTo(OutboxStatus.PENDING);
    }

    @Test
    void aTopicThatRecoversSendsItsEventsInOrder() throws Exception {
        OutboxEvent a = row("a"), b = row("b");
        pending(a, b);
        when(kafka.send(eq("T"), any(), any())).thenAnswer(i -> failed(new TimeoutException("no metadata")));
        when(kafka.send("health-check", "ping")).thenReturn(ok());
        publisher.processPendingEvents();
        clearInvocations(kafka);
        when(kafka.send(eq("T"), any(), any())).thenReturn(ok());
        publisher.processPendingEvents(); // still on hold
        verify(kafka, never()).send(eq("T"), any(), any());

        var held = OutboxEventPublisher.class.getDeclaredField("held");
        held.setAccessible(true);
        ((java.util.Map<?, ?>) held.get(publisher)).clear(); // the hold has run out
        publisher.processPendingEvents();
        var order = inOrder(kafka);
        order.verify(kafka).send("T", "a", "{}");
        order.verify(kafka).send("T", "b", "{}");
    }

    @Test
    void kafkaReturningBetweenTheSendAndThePingDelaysNothingAndKeepsTheOrder() {
        OutboxEvent a = row("a"), b = row("b");
        a.setAttempts(7); // from the outage so far
        pending(a, b);
        when(kafka.send("T", "a", "{}")).thenReturn(failed(new TimeoutException("no broker")), ok());
        when(kafka.send("T", "b", "{}")).thenReturn(ok());
        when(kafka.send("health-check", "ping")).thenReturn(ok());
        publisher.processPendingEvents();

        assertThat(List.of(a.getStatus(), b.getStatus())).containsOnly(OutboxStatus.SENT);
        var order = inOrder(kafka);
        order.verify(kafka, times(2)).send("T", "a", "{}");
        order.verify(kafka).send("T", "b", "{}");
    }

    @Test
    void theQueryReadsEventsInTheOrderTheyWereWritten() throws Exception {
        var query = java.util.Arrays.stream(OutboxEventRepository.class.getDeclaredMethods()).filter(m -> m.getName().equals("findDue")).findFirst()
                .orElseThrow().getAnnotation(org.springframework.data.jpa.repository.Query.class).value();
        assertThat(query).contains("not in :held").endsWith("order by e.nextRetryAt, e.createdAt");
        var emergencies = java.util.Arrays.stream(OutboxEventRepository.class.getDeclaredMethods()).filter(m -> m.getName().equals("findDueOfType")).findFirst()
                .orElseThrow().getAnnotation(org.springframework.data.jpa.repository.Query.class).value();
        assertThat(emergencies).endsWith("order by e.attempts, e.createdAt");
    }

    @Test
    void anEventKafkaCanNeverAcceptIsDeadLetteredAndTheNextOneGoesOut() {
        OutboxEvent big = row("big"), next = row("next");
        pending(big, next);
        when(kafka.send("T", "big", "{}")).thenReturn(failed(new RecordTooLargeException("too large")));
        when(kafka.send("T", "next", "{}")).thenReturn(CompletableFuture.completedFuture(null));
        publisher.processPendingEvents();

        assertThat(big.getStatus()).isEqualTo(OutboxStatus.DEAD_LETTER);
        assertThat(next.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    private final EmergencyEventPublisher emergencies = new EmergencyEventPublisher(rows, sender, new OutboxRetryPolicy());

    private void declared(OutboxEvent... events) {
        for (OutboxEvent e : events) of(e, EmergencyEventPublisher.TOPIC);
        when(rows.findDueOfType(any(), any(), eq(EmergencyEventPublisher.TOPIC), any())).thenAnswer(i -> java.util.Arrays.stream(events)
                .filter(e -> e.getStatus() == i.getArgument(0)).filter(e -> !e.getNextRetryAt().isAfter(i.getArgument(1))).toList());
    }

    @Test
    void anEmergencyGoesOutWhileAnotherTopicIsStuckAndTheCircuitIsOpen() throws Exception {
        OutboxEvent e = row("e");
        declared(e);
        pending(row("a"), e);
        when(kafka.send(eq("T"), any(), any())).thenReturn(new CompletableFuture<>()); // no answer: blocks for 15 s
        when(kafka.send(EmergencyEventPublisher.TOPIC, "e", "{}")).thenReturn(ok());
        Thread other = new Thread(publisher::processPendingEvents);
        other.start();
        verify(kafka, timeout(2000)).send("T", "a", "{}");
        emergencies.poll();
        assertThat(e.getStatus()).isEqualTo(OutboxStatus.SENT);
        other.interrupt();
        other.join(2000);
    }

    @Test
    void onlyTheEmergencyThreadSendsDeclaredEmergencies() {
        OutboxEvent e = of(row("e"), EmergencyEventPublisher.TOPIC);
        pending(e);
        publisher.processPendingEvents();
        verifyNoInteractions(kafka);
    }

    @Test
    void anEmergencyIsNeverGivenUpOnAndNoErrorEndsTheThread() {
        OutboxEvent a = row("a"), b = row("b");
        declared(a, b);
        when(kafka.send(any(), eq("a"), any())).thenReturn(failed(new RecordTooLargeException("refused")));
        when(kafka.send(any(), eq("b"), any())).thenReturn(ok());
        emergencies.poll();
        assertThat(a.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(a.getNextRetryAt()).isAfter(Instant.now().plusSeconds(50));
        assertThat(b.getStatus()).isEqualTo(OutboxStatus.SENT); // the refused one is not in its way

        OutboxEvent c = row("c"), d = row("d");
        declared(c, d);
        kafkaDown();
        for (int i = 0; i < 50; i++) emergencies.poll();
        assertThat(List.of(c.getStatus(), d.getStatus())).containsOnly(OutboxStatus.PENDING);
        assertThat(c.getAttempts()).isEqualTo(50);
        assertThat(c.getNextRetryAt()).isBefore(Instant.now());

        when(rows.findDueOfType(any(), any(), any(), any())).thenThrow(new IllegalStateException("database away"));
        emergencies.poll(); // does not throw
    }

    @Test
    void oneEmergencyThatKeepsFailingDoesNotHoldUpTheNext() {
        OutboxEvent odd = row("odd"), next = row("next");
        declared(odd, next);
        when(kafka.send(any(), eq("odd"), any())).thenAnswer(i -> failed(new TimeoutException("only this one")));
        when(kafka.send(any(), eq("next"), any())).thenReturn(ok());
        when(kafka.send("health-check", "ping")).thenReturn(ok());
        emergencies.poll(); // stops at the failure: working through more old ones could keep a new emergency waiting for minutes
        verify(kafka, never()).send(any(), eq("next"), any());
        emergencies.poll(); // a second later: the failed one is held back
        assertThat(next.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(odd.getStatus()).isEqualTo(OutboxStatus.PENDING);
    }

    @Test
    void theThreadStartsAndSurvivesEvenAnError() throws Exception {
        OutboxEvent e = row("e");
        of(e, EmergencyEventPublisher.TOPIC);
        when(rows.findDueOfType(any(), any(), any(), any())).thenThrow(new NoClassDefFoundError("x")).thenReturn(List.of(e));
        when(kafka.send(EmergencyEventPublisher.TOPIC, "e", "{}")).thenReturn(ok());
        assertThat(EmergencyEventPublisher.class.getDeclaredMethod("start").isAnnotationPresent(jakarta.annotation.PostConstruct.class)).isTrue();
        emergencies.start();
        try {
            verify(rows, timeout(5000).atLeastOnce()).save(e);
            assertThat(e.getStatus()).isEqualTo(OutboxStatus.SENT);
        } finally {
            emergencies.stop();
        }
    }
}
