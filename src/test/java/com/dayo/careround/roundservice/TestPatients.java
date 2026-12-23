package com.dayo.careround.roundservice;

import com.dayo.careround.patientservice.grpc.PatientExistsResponse;
import com.dayo.careround.roundservice.grpc.PatientVerificationClient;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** patient-service answers for unit tests. */
public final class TestPatients {

    private TestPatients() {}

    public static PatientVerificationClient admitted() {
        PatientVerificationClient client = mock(PatientVerificationClient.class);
        when(client.lookup(any())).thenReturn(reply("ADMITTED", UUID.randomUUID()));
        return client;
    }

    public static PatientVerificationClient discharged() {
        PatientVerificationClient client = mock(PatientVerificationClient.class);
        when(client.lookup(any())).thenReturn(reply("DISCHARGED", null));
        return client;
    }

    public static PatientVerificationClient down() {
        PatientVerificationClient client = mock(PatientVerificationClient.class);
        when(client.lookup(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
        return client;
    }

    public static PatientExistsResponse reply(String status, UUID ward) {
        return PatientExistsResponse.newBuilder().setExists(true).setStatus(status)
                .setWardId(ward == null ? "" : ward.toString()).build();
    }
}
