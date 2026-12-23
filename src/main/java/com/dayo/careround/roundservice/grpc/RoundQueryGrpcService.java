package com.dayo.careround.roundservice.grpc;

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
}
