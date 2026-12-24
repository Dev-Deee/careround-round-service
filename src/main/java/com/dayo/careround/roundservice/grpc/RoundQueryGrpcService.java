package com.dayo.careround.roundservice.grpc;

import com.dayo.careround.roundservice.data.repositories.EmergencyEpisodeRepository;
import com.dayo.careround.roundservice.data.repositories.RoundRepository;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import net.devh.boot.grpc.server.service.GrpcService;

import java.util.UUID;

@GrpcService
@RequiredArgsConstructor
public class RoundQueryGrpcService extends RoundQueryServiceGrpc.RoundQueryServiceImplBase {

    private final RoundRepository roundRepository;
    private final EmergencyEpisodeRepository emergencyEpisodeRepository;

    @Override
    public void getRoundWard(RoundWardRequest request, StreamObserver<RoundWardResponse> responseObserver) {
        UUID roundId;
        try {
            roundId = UUID.fromString(request.getRoundId());
        } catch (IllegalArgumentException e) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("round_id must be a UUID").asRuntimeException());
            return;
        }
        RoundWardResponse.Builder reply = RoundWardResponse.newBuilder();
        roundRepository.findKeyByPublicId(roundId).ifPresent(round -> reply.setFound(true).setWardId(round.getWardId().toString()));
        responseObserver.onNext(reply.build());
        responseObserver.onCompleted();
    }

    // Asked just before a family's emergency message is resent.
    @Override
    public void getEmergencyStatus(EmergencyStatusRequest request, StreamObserver<EmergencyStatusResponse> responseObserver) {
        UUID episodeId;
        try {
            episodeId = UUID.fromString(request.getEpisodeId());
        } catch (IllegalArgumentException e) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("episode_id must be a UUID").asRuntimeException());
            return;
        }
        EmergencyStatusResponse.Builder reply = EmergencyStatusResponse.newBuilder();
        emergencyEpisodeRepository.findById(episodeId).ifPresent(e -> reply.setFound(true).setActive(e.getResolvedAt() == null));
        responseObserver.onNext(reply.build());
        responseObserver.onCompleted();
    }
}
