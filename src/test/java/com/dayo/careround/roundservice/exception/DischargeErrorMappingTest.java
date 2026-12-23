package com.dayo.careround.roundservice.exception;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Through the real handler mapping, so a missing @ExceptionHandler is noticed. */
class DischargeErrorMappingTest {

    @RestController
    static class Throwing {
        @GetMapping("/down") void down() { throw new PatientServiceUnavailableException("x", null); }
        @GetMapping("/discharged") void discharged() { throw new PatientDischargedException("x"); }
        @GetMapping("/closed") void closed() { throw new ReviewNotResolvableException("x"); }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Throwing()).setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void theStatusesAreTheOnesClientsRelyOn() throws Exception {
        mvc.perform(get("/down")).andExpect(status().isServiceUnavailable());
        mvc.perform(get("/discharged")).andExpect(status().isConflict());
        mvc.perform(get("/closed")).andExpect(status().isConflict());
    }
}
