package com.dayo.careround.roundservice.grpc;

import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

class RoundQueryGrpcServiceTest {

    private final RoundRepository rounds = mock(RoundRepository.class);
    @SuppressWarnings("unchecked")
    private final StreamObserver<RoundWardResponse> observer = mock(StreamObserver.class);

    private void call(String id) {
        new RoundQueryGrpcService(rounds).getRoundWard(RoundWardRequest.newBuilder().setRoundId(id).build(), observer);
    }

    @Test
    void answersTheWardOfAKnownRoundAndNotFoundForAnother() {
        UUID id = UUID.randomUUID(), ward = UUID.randomUUID();
        RoundRepository.RoundKey key = mock(RoundRepository.RoundKey.class);
        when(key.getWardId()).thenReturn(ward);
        when(rounds.findKeyByPublicId(id)).thenReturn(Optional.of(key));
        call(id.toString());
        verify(observer).onNext(RoundWardResponse.newBuilder().setFound(true).setWardId(ward.toString()).build());
        call(UUID.randomUUID().toString());
        verify(observer).onNext(RoundWardResponse.getDefaultInstance());
    }

    @Test
    void aMalformedIdIsInvalidArgument() {
        call("x");
        verify(observer).onError(argThat(t -> Status.fromThrowable(t).getCode() == Status.Code.INVALID_ARGUMENT));
        verify(observer, never()).onNext(any());
    }

    private static <T> T any() { return org.mockito.ArgumentMatchers.any(); }
}
