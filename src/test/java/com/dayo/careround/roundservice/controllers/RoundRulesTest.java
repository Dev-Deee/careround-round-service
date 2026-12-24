package com.dayo.careround.roundservice.controllers;

import com.dayo.careround.roundservice.audit.PatientAccess;
import com.dayo.careround.roundservice.audit.PatientWards;
import com.dayo.careround.roundservice.audit.ReasonRequiredException;
import com.dayo.careround.roundservice.dto.request.CreateRoundRequest;
import com.dayo.careround.roundservice.grpc.ChargeVerificationClient;
import com.dayo.careround.roundservice.security.CareRoundPrincipal;
import com.dayo.careround.roundservice.services.RoundLifecycleService;
import com.dayo.careround.roundservice.services.RoundPatientReviewService;
import com.dayo.careround.roundservice.services.RoundService;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 11b: who may create a round, and which rounds a doctor sees. */
class RoundRulesTest {

    private final RoundService rounds = mock(RoundService.class);
    private final RoundPatientReviewService reviews = mock(RoundPatientReviewService.class);
    private final ChargeVerificationClient charge = mock(ChargeVerificationClient.class);
    private final PatientAccess access = mock(PatientAccess.class);
    private final PatientWards wards = mock(PatientWards.class);
    private final com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository reviewRows = mock(com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository.class);
    private final com.dayo.careround.roundservice.services.RoundAccess roundAccess = new com.dayo.careround.roundservice.services.RoundAccess(rounds, reviewRows, access, wards);
    private final RoundController controller = new RoundController(rounds, mock(RoundLifecycleService.class), reviews, charge, roundAccess, access, wards);
    private final UUID ward = UUID.randomUUID(), caller = UUID.randomUUID();
    private final CareRoundPrincipal nurse = new CareRoundPrincipal(caller, "NURSE", null, ward), doctor = new CareRoundPrincipal(caller, "DOCTOR", null, ward);

    @Test
    void aNurseCreatesARoundOnlyWhenInChargeScheduledOrNot() {
        for (Instant at : new Instant[]{null, Instant.now().plusSeconds(3600)}) {
            var request = new CreateRoundRequest(ward, List.of(), at);
            when(charge.isActiveChargeNurse(ward, caller)).thenReturn(false);
            assertThatThrownBy(() -> controller.create(request, nurse)).isInstanceOf(AccessDeniedException.class);
            verify(rounds, never()).create(eq(request), any(), any());
            when(charge.isActiveChargeNurse(ward, caller)).thenReturn(true);
            controller.create(request, nurse);
            verify(rounds).create(request, caller, "NURSE");
        }
    }

    @Test
    void aDoctorNeedsNoChargeNurse() {
        var request = new CreateRoundRequest(ward, List.of(), null);
        controller.create(request, doctor);
        verifyNoInteractions(charge);
        verify(access).openWard(ward);
        verify(rounds).create(request, caller, "DOCTOR");
    }

    @Test
    void aRoundOnAnotherWardNeedsAReason() {
        doThrow(new ReasonRequiredException()).when(access).openWard(ward);
        when(rounds.wardOf(any())).thenReturn(ward);
        UUID round = UUID.randomUUID();
        assertThatThrownBy(() -> controller.create(new CreateRoundRequest(ward, List.of(), null), doctor)).isInstanceOf(ReasonRequiredException.class);
        assertThatThrownBy(() -> controller.startRound(round, doctor)).isInstanceOf(ReasonRequiredException.class);
        assertThatThrownBy(() -> controller.endRound(round, doctor)).isInstanceOf(ReasonRequiredException.class);
        verify(rounds, never()).create(any(), any(), any());
    }

    @Test
    void aPatientOfAnotherWardOnTheRoundIsJudgedByTheirOwnWard() {
        UUID round = UUID.randomUUID(), own = UUID.randomUUID(), guest = UUID.randomUUID(), old = UUID.randomUUID(), other = UUID.randomUUID();
        when(rounds.wardOf(round)).thenReturn(ward);
        when(reviewRows.findPatientsAndWards(round)).thenReturn(List.of(new Object[]{own, ward}, new Object[]{guest, other}, new Object[]{old, null}));
        doAnswer(i -> { i.<java.util.Map<UUID, UUID>>getArgument(0).put(old, ward); return null; }).when(wards).complete(any());
        controller.patients(round);
        verify(access).open(own, ward);
        verify(access).open(guest, other);
        verify(access).open(old, ward);
        verify(access).read("REVIEW", null, guest);
        doThrow(new ReasonRequiredException()).when(access).open(guest, other);
        assertThatThrownBy(() -> controller.patients(round)).isInstanceOf(ReasonRequiredException.class);
        assertThatThrownBy(() -> controller.startRound(round, nurse)).isInstanceOf(ReasonRequiredException.class);
        assertThatThrownBy(() -> controller.endRound(round, nurse)).isInstanceOf(ReasonRequiredException.class);
        verify(reviews, times(1)).getByRoundPublicId(round);
    }

    @Test
    void acknowledgingATaskOfAnotherWardNeedsAReason() {
        UUID patient = UUID.randomUUID(), other = UUID.randomUUID();
        when(wards.wardOf(patient)).thenReturn(other);
        doThrow(new ReasonRequiredException()).when(access).open(patient, other);
        assertThatThrownBy(() -> controller.acknowledgeTask(UUID.randomUUID(), patient, UUID.randomUUID(), nurse)).isInstanceOf(ReasonRequiredException.class);
        verify(reviews, never()).acknowledgeTask(any(), any(), any(), any());
    }

    @Test
    void aDoctorAlsoSeesWhatIsScheduledInTheirWardUnlessTheyAskForTheirOwn() {
        controller.list(null, null, null, null, null, null, null, doctor);
        verify(rounds).list(null, caller, ward, null, null, null, null, null);
        controller.list(null, caller, null, null, null, null, null, doctor);
        verify(rounds).list(null, caller, null, null, null, null, null, null);
        assertThatThrownBy(() -> controller.list(null, UUID.randomUUID(), null, null, null, null, null, doctor)).isInstanceOf(AccessDeniedException.class);
    }
}
