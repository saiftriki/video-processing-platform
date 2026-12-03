package com.videoplatform.mainserver.processing;

import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.model.Job;
import com.videoplatform.mainserver.db.model.ProcessingState;
import com.videoplatform.mainserver.db.model.ProcessingStatus;
import com.videoplatform.mainserver.db.model.Video;
import com.videoplatform.mainserver.storage.StorageClient;
import io.grpc.Status;
import com.videoplatform.mainserver.storage.StorageException;
import java.io.IOException;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class JobRecovery implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(JobRecovery.class.getName());
    private final DB db;
    private final JobManager manager;
    private final StorageClient storage;
    private final long intervalSeconds;
    private final Instant resumeAfter;
    private final ScheduledExecutorService scheduler;

    public JobRecovery(DB db, JobManager manager, StorageClient storage, int leaseSeconds, long intervalSeconds) {
        this.db = Objects.requireNonNull(db);
        this.manager = Objects.requireNonNull(manager);
        this.storage = Objects.requireNonNull(storage);
        if (leaseSeconds < 1 || intervalSeconds < 1) throw new IllegalArgumentException("Invalid recovery interval");
        this.intervalSeconds = intervalSeconds;
        this.resumeAfter = Instant.now().plusSeconds(leaseSeconds);
        this.scheduler = Executors.newSingleThreadScheduledExecutor();
    }

    public void recover() throws IOException {
        for (Job snapshot : db.findActiveJobs()) {
            boolean publish = false;
            synchronized (db) {
                Job job = db.findJob(snapshot.id()).orElse(null);
                if (job == null) continue;
                Video video = db.findVideo(job.videoId()).orElseThrow(() -> new IOException("Job video missing"));
                ProcessingState current = state(video, job.type(), job.parameters());
                if (current != null && job.id().equals(current.jobId())
                        && (current.status() == ProcessingStatus.COMPLETED || current.status() == ProcessingStatus.FAILED)) {
                    db.removeFinalizedJob(job.id());
                    continue;
                }
                if (current == null || !job.id().equals(current.jobId())) {
                    if (job.status() == ProcessingStatus.QUEUED) {
                        try { db.restoreQueuedState(job.id()); }
                        catch (IllegalStateException e) { LOGGER.log(Level.WARNING, "Cannot reconcile job " + job.id(), e); continue; }
                    } else {
                        LOGGER.warning("Cannot reconcile processing job " + job.id());
                        continue;
                    }
                }
                publish = !job.published();
            }
            if (publish) {
                try { manager.publishPending(snapshot.id()); }
                catch (IOException e) { LOGGER.log(Level.WARNING, "Job republication failed: " + snapshot.id(), e); }
            }
        }
        for (Video video : db.findAllVideos()) {
            reconcileMissing(video, JobType.ANALYZE_VIDEO, new JobParameters(null, null), video.analysis());
            reconcileMissing(video, JobType.EXTRACT_AUDIO, new JobParameters(null, null), video.extractedAudio());
            for (var entry : video.resizes().entrySet()) {
                String[] parts = entry.getKey().split("x");
                reconcileMissing(video, JobType.RESIZE, new JobParameters(Integer.parseInt(parts[0]), Integer.parseInt(parts[1])), entry.getValue());
            }
        }
    }

    private void reconcileMissing(Video video, JobType type, JobParameters parameters, ProcessingState state) throws IOException {
        if (state == null || (state.status() != ProcessingStatus.QUEUED && state.status() != ProcessingStatus.PROCESSING)
                || state.jobId() == null || db.findJob(state.jobId()).isPresent()) return;
        if (state.status() == ProcessingStatus.PROCESSING && Instant.now().isBefore(resumeAfter)) return;
        if (type == JobType.ANALYZE_VIDEO && state.status() == ProcessingStatus.QUEUED) {
            FileRef original = FileRef.newBuilder().setVideoId(video.videoId()).setFilename("original." + video.extension()).build();
            try {
                storage.getFileInfo(original);
                db.restoreAnalysisJob(video.videoId(), Instant.now());
                manager.publishPending(state.jobId());
                return;
            } catch (StorageException e) {
                if (e.code() != Status.Code.NOT_FOUND) throw e;
            } catch (IllegalStateException e) {
                LOGGER.log(Level.WARNING, "Analysis changed during recovery", e);
                return;
            }
        }
        try { db.failMissingJob(video.videoId(), type, parameters, state.jobId(), "MISSING_JOB"); }
        catch (IllegalStateException e) { LOGGER.log(Level.WARNING, "Treatment changed during recovery", e); }
    }

    public void start() {
        scheduler.scheduleWithFixedDelay(() -> {
            try { recover(); } catch (IOException | RuntimeException e) { LOGGER.log(Level.WARNING, "Job recovery failed", e); }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    @Override public void close() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) scheduler.shutdownNow();
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static ProcessingState state(Video video, JobType type, JobParameters parameters) {
        return switch (type) {
            case ANALYZE_VIDEO -> video.analysis();
            case EXTRACT_AUDIO -> video.extractedAudio();
            case RESIZE -> video.resizes().get(parameters.width() + "x" + parameters.height());
        };
    }
}
