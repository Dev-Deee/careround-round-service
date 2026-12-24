package com.dayo.careround.roundservice.grpc;

import com.dayo.careround.roundservice.data.models.EmergencyEpisode;
import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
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
    private final EmergencyEpisodeRepository episodes = mock(EmergencyEpisodeRepository.class);
    @SuppressWarnings("unchecked")
    private final StreamObserver<RoundWardResponse> observer = mock(StreamObserver.class);

    private void call(String id) {
        new RoundQueryGrpcService(rounds, episodes).getRoundWard(RoundWardRequest.newBuilder().setRoundId(id).build(), observer);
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

    @Test
    void anEmergencyIsActiveUntilItIsStabilized() {
        @SuppressWarnings("unchecked")
        StreamObserver<EmergencyStatusResponse> answers = mock(StreamObserver.class);
        RoundQueryGrpcService service = new RoundQueryGrpcService(rounds, episodes);
        UUID id = UUID.randomUUID();
        EmergencyStatusRequest request = EmergencyStatusRequest.newBuilder().setEpisodeId(id.toString()).build();
        service.getEmergencyStatus(request, answers);
        verify(answers).onNext(EmergencyStatusResponse.getDefaultInstance()); // unknown
        EmergencyEpisode episode = new EmergencyEpisode();
        when(episodes.findById(id)).thenReturn(Optional.of(episode));
        service.getEmergencyStatus(request, answers);
        verify(answers).onNext(EmergencyStatusResponse.newBuilder().setFound(true).setActive(true).build());
        episode.setResolvedAt(java.time.Instant.now());
        service.getEmergencyStatus(request, answers);
        verify(answers).onNext(EmergencyStatusResponse.newBuilder().setFound(true).build());
    }

    private static <T> T any() { return org.mockito.ArgumentMatchers.any(); }
}
