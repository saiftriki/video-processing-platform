package com.videoplatform.mainserver.processing.grpc;

import com.videoplatform.contracts.grpc.jobcontrol.CompletionRequest;
import com.videoplatform.contracts.grpc.jobcontrol.FailureRequest;
import com.videoplatform.contracts.grpc.jobcontrol.JobControlServiceGrpc;
import com.videoplatform.contracts.grpc.jobcontrol.JobResponse;
import com.videoplatform.contracts.grpc.jobcontrol.ProgressRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobResponse;
import com.videoplatform.mainserver.processing.JobManager;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class JobControlServiceImpl extends JobControlServiceGrpc.JobControlServiceImplBase {
    private static final Logger LOGGER = Logger.getLogger(JobControlServiceImpl.class.getName());
    private final JobManager manager;

    public JobControlServiceImpl(JobManager manager) {
        this.manager = Objects.requireNonNull(manager);
    }

    @Override
    public void startJob(StartJobRequest request, StreamObserver<StartJobResponse> observer) {
        try {
            observer.onNext(manager.startJob(request));
            observer.onCompleted();
        } catch (StatusRuntimeException e) {
            observer.onError(e.getStatus().getCode().toStatus().asRuntimeException());
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Job control failed", e);
            observer.onError(Status.INTERNAL.withDescription("Job control failed").asRuntimeException());
        }
    }

    @Override
    public void updateProgress(ProgressRequest request, StreamObserver<JobResponse> observer) {
        try {
            observer.onNext(manager.updateProgress(request));
            observer.onCompleted();
        } catch (StatusRuntimeException e) {
            observer.onError(e.getStatus().getCode().toStatus().asRuntimeException());
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Job control failed", e);
            observer.onError(Status.INTERNAL.withDescription("Job control failed").asRuntimeException());
        }
    }

    @Override
    public void completeJob(CompletionRequest request, StreamObserver<JobResponse> observer) {
        try {
            observer.onNext(manager.completeJob(request));
            observer.onCompleted();
        } catch (StatusRuntimeException e) {
            observer.onError(e.getStatus().getCode().toStatus().asRuntimeException());
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Job control failed", e);
            observer.onError(Status.INTERNAL.withDescription("Job control failed").asRuntimeException());
        }
    }

    @Override
    public void failJob(FailureRequest request, StreamObserver<JobResponse> observer) {
        try {
            observer.onNext(manager.failJob(request));
            observer.onCompleted();
        } catch (StatusRuntimeException e) {
            observer.onError(e.getStatus().getCode().toStatus().asRuntimeException());
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Job control failed", e);
            observer.onError(Status.INTERNAL.withDescription("Job control failed").asRuntimeException());
        }
    }
}
