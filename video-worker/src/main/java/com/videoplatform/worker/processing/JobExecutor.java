package com.videoplatform.worker.processing;

import com.videoplatform.contracts.grpc.jobcontrol.AnalysisResult;
import com.videoplatform.contracts.grpc.jobcontrol.AttemptRef;
import com.videoplatform.contracts.grpc.jobcontrol.CompletionRequest;
import com.videoplatform.contracts.grpc.jobcontrol.FailureRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobResponse;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.jms.JobMessage;
import com.videoplatform.worker.config.WorkerConfig;
import com.videoplatform.worker.grpc.JobControlClient;
import com.videoplatform.worker.grpc.StorageClient;
import com.videoplatform.worker.grpc.StorageException;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalLong;
import java.util.UUID;

public final class JobExecutor {
    private final WorkerConfig config;
    private final JobControlClient control;
    private final StorageClient storage;
    private final MediaProcessor media;

    public JobExecutor(WorkerConfig config, JobControlClient control, StorageClient storage, MediaProcessor media) {
        this.config = config;
        this.control = control;
        this.storage = storage;
        this.media = media;
    }

    public boolean execute(JobMessage job, StartJobResponse authorization, long startedNanos) throws IOException {
        validateAuthorization(job, authorization);
        AttemptRef attempt = AttemptRef.newBuilder().setJobId(job.jobId()).setWorkerId(config.workerId())
                .setAttemptId(authorization.getAttemptId()).build();
        Context.CancellableContext context = Context.current().withCancellation();
        Context previous = context.attach();
        try (JobWorkspace workspace = new JobWorkspace(config.tempDirectory(), config.workerId(), job.jobId(), authorization.getAttemptId());
             ProgressReporter reporter = new ProgressReporter(control, attempt, authorization.getLeaseSeconds(),
                     config.progressIntervalMillis(), startedNanos, context, Thread.currentThread())) {
            long size = storage.getFileInfo(authorization.getOriginal()).getSizeBytes();
            try (OutputStream output = Files.newOutputStream(workspace.input())) {
                storage.download(authorization.getOriginal(), output, size);
            }
            reporter.setProgress(10);
            MediaMetadata metadata;
            Path result;
            try {
                metadata = media.probe(workspace.input());
                switch (job.type()) {
                    case ANALYZE_VIDEO -> {
                        result = workspace.output("jpg");
                        media.createThumbnail(workspace.input(), result);
                    }
                    case RESIZE -> {
                        result = workspace.output("mp4");
                        media.resize(workspace.input(), result, job.parameters().width(), job.parameters().height(), reporter::setProgress);
                    }
                    case EXTRACT_AUDIO -> {
                        if (!metadata.hasAudio()) return fail(attempt, reporter, "NO_AUDIO", "Audio stream missing");
                        result = workspace.output("mp3");
                        media.extractAudio(workspace.input(), result, reporter::setProgress);
                    }
                    default -> throw new IllegalArgumentException("Invalid job type");
                }
            } catch (MediaException | IllegalArgumentException e) {
                return fail(attempt, reporter, "INVALID_MEDIA", "Invalid media or processing parameters");
            }
            reporter.setProgress(90);
            if (!reporter.sendHeartbeat()) return false;
            try (InputStream input = Files.newInputStream(result)) {
                storage.upload(authorization.getOutput(), input, OptionalLong.of(Files.size(result)));
            } catch (StorageException e) {
                if (e.code() == Status.Code.ALREADY_EXISTS) {
                    return fail(attempt, reporter, "ORPHANED_RESULT", "Result requires maintenance");
                }
                throw e;
            }
            reporter.setProgress(99);
            CompletionRequest.Builder completion = CompletionRequest.newBuilder().setAttempt(attempt);
            if (job.type() == com.videoplatform.contracts.jms.JobType.ANALYZE_VIDEO) {
                completion.setAnalysis(AnalysisResult.newBuilder().setWidth(metadata.width()).setHeight(metadata.height())
                        .setDurationSeconds(metadata.durationSeconds()).setHasAudio(metadata.hasAudio())
                        .setThumbnail(authorization.getOutput()));
            } else {
                completion.setOutput(authorization.getOutput());
            }
            while (!reporter.isCancelled()) {
                try {
                    return control.completeJob(completion.build()).getAccepted();
                } catch (StatusRuntimeException e) {
                    if (e.getStatus().getCode() != Status.Code.UNAVAILABLE && e.getStatus().getCode() != Status.Code.DEADLINE_EXCEEDED) throw e;
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            return false;
        } finally {
            context.detach(previous);
            context.cancel(null);
        }
    }

    private boolean fail(AttemptRef attempt, ProgressReporter reporter, String code, String message) {
        if (reporter.isCancelled()) return false;
        return control.failJob(FailureRequest.newBuilder().setAttempt(attempt).setErrorCode(code).setMessage(message).build()).getAccepted();
    }

    private void validateAuthorization(JobMessage job, StartJobResponse authorization) {
        UUID.fromString(authorization.getAttemptId());
        FileRef original = authorization.getOriginal();
        FileRef output = authorization.getOutput();
        String expected = switch (job.type()) {
            case ANALYZE_VIDEO -> "thumbnail.jpg";
            case EXTRACT_AUDIO -> "audio.mp3";
            case RESIZE -> job.parameters().width() + "x" + job.parameters().height() + ".mp4";
        };
        if (authorization.getLeaseSeconds() < 1 || !job.videoId().equals(original.getVideoId())
                || !job.videoId().equals(output.getVideoId()) || !expected.equals(output.getFilename())
                || !("original.mp4".equals(original.getFilename()) || "original.mov".equals(original.getFilename()))) {
            throw new IllegalArgumentException("Invalid authorization");
        }
    }
}
