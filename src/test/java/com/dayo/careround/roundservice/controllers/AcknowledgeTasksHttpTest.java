package com.dayo.careround.roundservice.controllers;

import com.dayo.careround.roundservice.exception.GlobalExceptionHandler;
import com.dayo.careround.roundservice.grpc.ChargeVerificationClient;
import com.dayo.careround.roundservice.security.CareRoundPrincipal;
import com.dayo.careround.roundservice.services.RoundLifecycleService;
import com.dayo.careround.roundservice.services.RoundPatientReviewService;
import com.dayo.careround.roundservice.services.RoundService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Set;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 11c: a request that does not name its tasks is a 400 and never reaches the service. */
class AcknowledgeTasksHttpTest {

    private final RoundPatientReviewService reviews = mock(RoundPatientReviewService.class);
    private final UUID caller = UUID.randomUUID(), review = UUID.randomUUID(), task = UUID.randomUUID();
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new RoundPatientReviewController(reviews, mock(com.dayo.careround.roundservice.services.RoundAccess.class), mock(com.dayo.careround.roundservice.audit.PatientAccess.class), mock(com.dayo.careround.roundservice.audit.PatientWards.class)), new RoundController(mock(RoundService.class),
                    mock(RoundLifecycleService.class), reviews, mock(ChargeVerificationClient.class), mock(com.dayo.careround.roundservice.services.RoundAccess.class), mock(com.dayo.careround.roundservice.audit.PatientAccess.class), mock(com.dayo.careround.roundservice.audit.PatientWards.class)))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @BeforeEach
    void signIn() {
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken(new CareRoundPrincipal(caller, "DOCTOR", null, null), null));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "null", "{\"taskIds\":null}", "{\"taskIds\":[]}", "{\"taskIds\":[null]}", "{\"taskIds\":\"all\"}",
            "{\"taskIds\":[\"all\"]}", "{\"taskIDs\":[\"6f0e0f0a-1111-4222-8333-444455556666\"]}",
            "{\"tasks\":[\"6f0e0f0a-1111-4222-8333-444455556666\"]}"})
    void withoutNamedTasksItIsRefused(String body) throws Exception {
        mvc.perform(post("/api/v1/reviews/{id}/acknowledge-tasks", review).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(reviews);
    }

    @Test
    void aRequestWithNeitherBodyNorContentTypeIsRefused() throws Exception {
        mvc.perform(post("/api/v1/reviews/{id}/acknowledge-tasks", review)).andExpect(status().isBadRequest());
        verifyNoInteractions(reviews);
    }

    private static <C> C secured(C controller) { // with its @PreAuthorize rules applied, as in the running service
        var factory = new org.springframework.aop.framework.ProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAdvisor(org.springframework.security.authorization.method.AuthorizationManagerBeforeMethodInterceptor.preAuthorize());
        @SuppressWarnings("unchecked") C proxy = (C) factory.getProxy();
        return proxy;
    }

    @ParameterizedTest
    @CsvSource({"ADMIN,403", "DOCTOR,204", "NURSE,204"})
    void onlyDoctorsAndNursesAcknowledge(String role, int acknowledged) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken(new CareRoundPrincipal(caller, role, null, null), null, "ROLE_" + role));
        MockMvc real = MockMvcBuilders.standaloneSetup(secured(new RoundPatientReviewController(reviews, mock(com.dayo.careround.roundservice.services.RoundAccess.class), mock(com.dayo.careround.roundservice.audit.PatientAccess.class), mock(com.dayo.careround.roundservice.audit.PatientWards.class))),
                        secured(new RoundController(mock(RoundService.class), mock(RoundLifecycleService.class), reviews, mock(ChargeVerificationClient.class), mock(com.dayo.careround.roundservice.services.RoundAccess.class), mock(com.dayo.careround.roundservice.audit.PatientAccess.class), mock(com.dayo.careround.roundservice.audit.PatientWards.class))))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).setControllerAdvice(new GlobalExceptionHandler()).build();
        UUID round = UUID.randomUUID();
        real.perform(post("/api/v1/reviews/{id}/acknowledge-tasks", review).contentType(MediaType.APPLICATION_JSON)
                .content("{\"taskIds\":[\"" + task + "\"]}")).andExpect(status().is(acknowledged));
        real.perform(post("/api/v1/rounds/{r}/patients/{p}/tasks/{t}/acknowledge", round, UUID.randomUUID(), task)).andExpect(status().is(acknowledged));
    }

    @Test
    void namedTasksReachTheServiceWithTheCaller() throws Exception {
        mvc.perform(post("/api/v1/reviews/{id}/acknowledge-tasks", review).contentType(MediaType.APPLICATION_JSON)
                .content("{\"taskIds\":[\"" + task + "\"]}")).andExpect(status().isNoContent());
        verify(reviews).patientOf(review); // whose tasks they are, for the ward check
        verify(reviews).acknowledgeTasks(review, Set.of(task), caller);

        UUID round = UUID.randomUUID(), patient = UUID.randomUUID();
        mvc.perform(post("/api/v1/rounds/{r}/patients/{p}/tasks/{t}/acknowledge", round, patient, task)).andExpect(status().isNoContent());
        verify(reviews).acknowledgeTask(round, patient, task, caller);
        mvc.perform(post("/api/v1/rounds/{r}/patients/{p}/tasks/all/acknowledge", round, patient)).andExpect(status().isBadRequest());
        verifyNoMoreInteractions(reviews);
    }
}
