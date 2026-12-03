package com.videoplatform.mainserver.processing;

import com.videoplatform.contracts.grpc.jobcontrol.AnalysisResult;
import com.videoplatform.contracts.grpc.jobcontrol.AttemptRef;
import com.videoplatform.contracts.grpc.jobcontrol.CompletionRequest;
import com.videoplatform.contracts.grpc.jobcontrol.FailureRequest;
import com.videoplatform.contracts.grpc.jobcontrol.JobResponse;
import com.videoplatform.contracts.grpc.jobcontrol.ProgressRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartDecision;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobResponse;
import com.videoplatform.contracts.grpc.storage.FileInfo;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.jms.JobMessage;
import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.model.Dimensions;
import com.videoplatform.mainserver.db.model.Job;
import com.videoplatform.mainserver.db.model.ProcessingState;
import com.videoplatform.mainserver.db.model.ProcessingStatus;
import com.videoplatform.mainserver.db.model.Video;
import com.videoplatform.mainserver.processing.jms.JobPublisher;
import com.videoplatform.mainserver.storage.StorageClient;
import com.videoplatform.mainserver.storage.StorageException;
import io.grpc.Status;
import jakarta.jms.JMSException;
import java.io.IOException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class JobManager {
    private final DB db;
    private final JobPublisher publisher;
    private final StorageClient storage;
    private final int leaseSeconds;
    private final Instant resumeAfter;
    private final Set<String> previousAttempts = new HashSet<>();
    private final Set<String> publishing = new HashSet<>();

    public JobManager(DB db, JobPublisher publisher, StorageClient storage, int leaseSeconds) {
        this.db = Objects.requireNonNull(db);
        this.publisher = Objects.requireNonNull(publisher);
        this.storage = Objects.requireNonNull(storage);
        if (leaseSeconds < 1) throw new IllegalArgumentException("Invalid lease");
        this.leaseSeconds = leaseSeconds;
        this.resumeAfter = Instant.now().plusSeconds(leaseSeconds);
        for (Job job : db.findActiveJobs()) {
            if (job.status() == ProcessingStatus.PROCESSING) previousAttempts.add(job.id());
        }
    }

    public String submitAnalysis(String videoId) throws IOException {
        return submit(null, videoId, JobType.ANALYZE_VIDEO, new JobParameters(null, null));
    }

    public String submitVideoWithAnalysis(Video video) throws IOException {
        Objects.requireNonNull(video);
        String id = video.analysis().jobId();
        Job job = new Job(id, video.videoId(), JobType.ANALYZE_VIDEO, new JobParameters(null, null),
                ProcessingStatus.QUEUED, false, null, null, 0, null, Instant.now());
        db.createVideoWithAnalysisJob(video, job);
        publishPending(id);
        return id;
    }

    public String submitResize(int userId, String videoId, int width, int height) throws IOException {
        return submit(userId, videoId, JobType.RESIZE, new JobParameters(width, height));
    }

    public String submitAudioExtraction(int userId, String videoId) throws IOException {
        return submit(userId, videoId, JobType.EXTRACT_AUDIO, new JobParameters(null, null));
    }

    private String submit(Integer userId, String videoId, JobType type, JobParameters parameters) throws IOException {
        String id = UUID.randomUUID().toString();
        synchronized (db) {
            Video video = db.findVideo(videoId).orElseThrow(() -> new IllegalArgumentException("Video not found"));
            if (userId != null && userId != video.userId()) throw new IllegalArgumentException("Video not found");
            db.createJob(new Job(id, videoId, type, parameters, ProcessingStatus.QUEUED, false,
                    null, null, 0, null, Instant.now()));
        }
        publishPending(id);
        return id;
    }

    public void publishPending(String id) throws IOException {
        synchronized (publishing) {
            if (!publishing.add(id)) return;
        }
        try {
            Job job = db.findJob(id).orElse(null);
            if (job == null || job.published()) return;
            try {
                publisher.publish(new JobMessage(job.id(), job.videoId(), job.type(), job.parameters()));
            } catch (JMSException e) {
                throw new IOException("Job publication failed", e);
            }
            db.markJobPublished(id);
        } finally {
            synchronized (publishing) { publishing.remove(id); }
        }
    }

    public StartJobResponse startJob(StartJobRequest request) {
        if (!validId(request.getJobId()) || request.getWorkerId().isBlank() || request.getDeliveryCount() < 1)
            throw status(Status.INVALID_ARGUMENT);
        synchronized (db) {
            Job job = db.findJob(request.getJobId()).orElse(null);
            if (job == null) {
                if (db.findFinalizedState(request.getJobId()).isPresent()) return decision(StartDecision.ALREADY_FINALIZED);
                throw status(Status.NOT_FOUND);
            }
            Video video = db.findVideo(job.videoId()).orElseThrow(() -> status(Status.INTERNAL));
            ProcessingState current = state(video, job);
            if (current == null || current.status() == ProcessingStatus.NOT_REQUESTED) return decision(StartDecision.RETRY_LATER);
            if (current.status() == ProcessingStatus.FAILED && !job.id().equals(current.jobId()))
                return decision(StartDecision.RETRY_LATER);
            if (!job.id().equals(current.jobId())) return decision(StartDecision.ALREADY_FINALIZED);
            if (current.status() == ProcessingStatus.COMPLETED || current.status() == ProcessingStatus.FAILED)
                return decision(StartDecision.ALREADY_FINALIZED);
            if (previousAttempts.contains(job.id()) && Instant.now().isBefore(resumeAfter)) return decision(StartDecision.RETRY_LATER);
            if (job.leaseExpiresAt() != null && job.leaseExpiresAt().isAfter(Instant.now())
                    && (!request.getWorkerId().equals(job.workerId()) || request.getDeliveryCount() != job.deliveryCount()))
                return decision(StartDecision.BUSY);
            try {
                Job started = db.startJob(job.id(), request.getWorkerId(), request.getDeliveryCount(),
                        UUID.randomUUID().toString(), Instant.now().plusSeconds(leaseSeconds));
                int seconds = (int) Math.max(1, java.time.Duration.between(Instant.now(), started.leaseExpiresAt()).toSeconds());
                return StartJobResponse.newBuilder().setDecision(StartDecision.EXECUTE).setAttemptId(started.attemptId())
                        .setOriginal(original(video)).setOutput(output(job)).setLeaseSeconds(seconds).build();
            } catch (IOException e) { return decision(StartDecision.RETRY_LATER); }
            catch (IllegalStateException e) { throw status(Status.FAILED_PRECONDITION); }
        }
    }

    public JobResponse updateProgress(ProgressRequest request) {
        if (!request.hasAttempt() || !validAttempt(request.getAttempt()) || request.getProgress() < 0 || request.getProgress() > 99)
            throw status(Status.INVALID_ARGUMENT);
        AttemptRef attempt = request.getAttempt();
        try {
            db.updateProgress(attempt.getJobId(), attempt.getWorkerId(), attempt.getAttemptId(), request.getProgress(), Instant.now().plusSeconds(leaseSeconds));
            return accepted();
        } catch (IllegalStateException e) { throw status(Status.FAILED_PRECONDITION); }
    }

    public JobResponse completeJob(CompletionRequest request) {
        if (!request.hasAttempt() || !validAttempt(request.getAttempt()) || request.getResultCase() == CompletionRequest.ResultCase.RESULT_NOT_SET)
            throw status(Status.INVALID_ARGUMENT);
        AttemptRef attempt = request.getAttempt();
        Job job;
        synchronized (db) {
            job = db.findJob(attempt.getJobId()).orElse(null);
            if (job == null) {
                try { db.completeJob(attempt.getJobId(), attempt.getWorkerId(), attempt.getAttemptId(), null, null, null); return accepted(); }
                catch (IOException e) { throw status(Status.UNAVAILABLE); }
                catch (IllegalStateException e) { throw status(Status.FAILED_PRECONDITION); }
            }
            Video video = db.findVideo(job.videoId()).orElseThrow(() -> status(Status.INTERNAL));
            ProcessingState current = state(video, job);
            if (current != null && current.status() == ProcessingStatus.COMPLETED
                    && job.id().equals(current.jobId()) && attempt.getAttemptId().equals(current.attemptId())) {
                try { db.completeJob(attempt.getJobId(), attempt.getWorkerId(), attempt.getAttemptId(), null, null, null); return accepted(); }
                catch (IOException e) { throw status(Status.UNAVAILABLE); }
                catch (IllegalStateException e) { throw status(Status.FAILED_PRECONDITION); }
            }
            validateActive(job, attempt);
        }
        FileRef expected = output(job);
        Dimensions dimensions = null;
        Double duration = null;
        Boolean hasAudio = null;
        if (job.type() == JobType.ANALYZE_VIDEO) {
            if (!request.hasAnalysis()) throw status(Status.INVALID_ARGUMENT);
            AnalysisResult analysis = request.getAnalysis();
            if (analysis.getWidth() <= 0 || analysis.getHeight() <= 0 || !Double.isFinite(analysis.getDurationSeconds())
                    || analysis.getDurationSeconds() < 0 || !analysis.hasThumbnail() || !expected.equals(analysis.getThumbnail()))
                throw status(Status.INVALID_ARGUMENT);
            dimensions = new Dimensions(analysis.getWidth(), analysis.getHeight());
            duration = analysis.getDurationSeconds(); hasAudio = analysis.getHasAudio();
        } else if (!request.hasOutput() || !expected.equals(request.getOutput())) throw status(Status.INVALID_ARGUMENT);
        try {
            FileInfo info = storage.getFileInfo(expected);
            String expectedMime = job.type() == JobType.ANALYZE_VIDEO ? "image/jpeg"
                    : job.type() == JobType.RESIZE ? "video/mp4" : "audio/mpeg";
            if (info.getSizeBytes() <= 0 || !expectedMime.equals(info.getContentType())) throw status(Status.FAILED_PRECONDITION);
            db.completeJob(attempt.getJobId(), attempt.getWorkerId(), attempt.getAttemptId(), dimensions, duration, hasAudio);
            return accepted();
        } catch (StorageException e) {
            throw status(e.code() == Status.Code.NOT_FOUND ? Status.FAILED_PRECONDITION : Status.UNAVAILABLE);
        } catch (IOException e) { throw status(Status.UNAVAILABLE); }
        catch (IllegalStateException e) { throw status(Status.FAILED_PRECONDITION); }
    }

    public JobResponse failJob(FailureRequest request) {
        if (!request.hasAttempt() || !validAttempt(request.getAttempt()) || !request.getErrorCode().matches("[A-Z][A-Z0-9_]{0,63}"))
            throw status(Status.INVALID_ARGUMENT);
        AttemptRef attempt = request.getAttempt();
        try {
            db.failJob(attempt.getJobId(), attempt.getWorkerId(), attempt.getAttemptId(), request.getErrorCode());
            return accepted();
        } catch (IOException e) { throw status(Status.UNAVAILABLE); }
        catch (IllegalStateException e) { throw status(Status.FAILED_PRECONDITION); }
    }

    public void failExhaustedJob(String jobId) throws IOException {
        synchronized (db) {
            if (previousAttempts.contains(jobId) && Instant.now().isBefore(resumeAfter)) {
                throw new IllegalStateException("Job recovery is pending");
            }
            db.failExhaustedJob(jobId, "DELIVERY_EXHAUSTED");
        }
    }

    private void validateActive(Job job, AttemptRef attempt) {
        if (job.status() != ProcessingStatus.PROCESSING || !attempt.getWorkerId().equals(job.workerId())
                || !attempt.getAttemptId().equals(job.attemptId()) || job.leaseExpiresAt() == null
                || !job.leaseExpiresAt().isAfter(Instant.now())) throw status(Status.FAILED_PRECONDITION);
    }

    private static ProcessingState state(Video video, Job job) {
        return switch (job.type()) {
            case ANALYZE_VIDEO -> video.analysis();
            case EXTRACT_AUDIO -> video.extractedAudio();
            case RESIZE -> video.resizes().get(job.parameters().width() + "x" + job.parameters().height());
        };
    }
    private static FileRef original(Video video) {
        return FileRef.newBuilder().setVideoId(video.videoId()).setFilename("original." + video.extension()).build();
    }
    private static FileRef output(Job job) {
        String name = switch (job.type()) {
            case ANALYZE_VIDEO -> "thumbnail.jpg";
            case EXTRACT_AUDIO -> "audio.mp3";
            case RESIZE -> job.parameters().width() + "x" + job.parameters().height() + ".mp4";
        };
        return FileRef.newBuilder().setVideoId(job.videoId()).setFilename(name).build();
    }
    private static boolean validAttempt(AttemptRef attempt) {
        return validId(attempt.getJobId()) && validId(attempt.getAttemptId()) && !attempt.getWorkerId().isBlank();
    }
    private static boolean validId(String id) {
        try { return UUID.fromString(id).toString().equals(id); } catch (IllegalArgumentException e) { return false; }
    }
    private static io.grpc.StatusRuntimeException status(Status status) { return status.asRuntimeException(); }
    private static StartJobResponse decision(StartDecision value) { return StartJobResponse.newBuilder().setDecision(value).build(); }
    private static JobResponse accepted() { return JobResponse.newBuilder().setAccepted(true).build(); }
}
