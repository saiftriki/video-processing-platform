package com.videoplatform.worker.grpc;

import com.videoplatform.contracts.grpc.jobcontrol.CompletionRequest;
import com.videoplatform.contracts.grpc.jobcontrol.FailureRequest;
import com.videoplatform.contracts.grpc.jobcontrol.JobControlServiceGrpc;
import com.videoplatform.contracts.grpc.jobcontrol.JobResponse;
import com.videoplatform.contracts.grpc.jobcontrol.ProgressRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobResponse;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.util.concurrent.TimeUnit;

public final class JobControlClient implements AutoCloseable {
    private final ManagedChannel channel;
    private final JobControlServiceGrpc.JobControlServiceBlockingStub stub;
    private final long timeoutSeconds;

    public JobControlClient(String host, int port, int maxInboundMessageSize, long timeoutSeconds) {
        if (host == null || host.isBlank() || port < 1 || port > 65535 || maxInboundMessageSize < 1 || timeoutSeconds < 1) {
            throw new IllegalArgumentException("Invalid job control configuration");
        }
        channel = ManagedChannelBuilder.forAddress(host, port).usePlaintext().maxInboundMessageSize(maxInboundMessageSize).build();
        stub = JobControlServiceGrpc.newBlockingStub(channel);
        this.timeoutSeconds = timeoutSeconds;
    }

    public StartJobResponse startJob(StartJobRequest request) {
        return stub.withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS).startJob(request);
    }

    public JobResponse updateProgress(ProgressRequest request) {
        return stub.withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS).updateProgress(request);
    }

    public JobResponse completeJob(CompletionRequest request) {
        return stub.withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS).completeJob(request);
    }

    public JobResponse failJob(FailureRequest request) {
        return stub.withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS).failJob(request);
    }

    @Override
    public void close() {
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) channel.shutdownNow();
        } catch (InterruptedException e) {
            channel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
