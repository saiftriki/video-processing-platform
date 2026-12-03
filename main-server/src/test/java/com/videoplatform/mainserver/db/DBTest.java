package com.videoplatform.mainserver.db;

import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.mainserver.db.model.Dimensions;
import com.videoplatform.mainserver.db.model.Job;
import com.videoplatform.mainserver.db.model.ProcessingState;
import com.videoplatform.mainserver.db.model.ProcessingStatus;
import com.videoplatform.mainserver.db.model.User;
import com.videoplatform.mainserver.db.model.Video;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DBTest {
    @TempDir Path directory;

    @Test
    void keepsFailedStateWhenQueuedJobHasDifferentId() throws Exception {
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        String videoId = UUID.randomUUID().toString();
        String failedJobId = UUID.randomUUID().toString();
        String queuedJobId = UUID.randomUUID().toString();
        ProcessingState done = new ProcessingState(ProcessingStatus.COMPLETED, 100, null, null, null);
        ProcessingState failed = new ProcessingState(ProcessingStatus.FAILED, 25, failedJobId,
                UUID.randomUUID().toString(), "PROCESSING_FAILED");
        Video video = new Video(1, videoId, "clip", "mp4", 1, new Dimensions(1920, 1080), 10.0,
                true, done, failed, Map.of());
        Job queued = new Job(queuedJobId, videoId, JobType.EXTRACT_AUDIO, new JobParameters(null, null),
                ProcessingStatus.QUEUED, false, null, null, 0, null, Instant.now());
        store.save("videos.json", List.of(video));
        store.save("jobs.json", List.of(queued));
        DB db = new DB(directory);
        assertThrows(IllegalStateException.class, () -> db.restoreQueuedState(queuedJobId));
        assertEquals(failed, db.findVideo(videoId).orElseThrow().extractedAudio());
        assertEquals(queued, db.findJob(queuedJobId).orElseThrow());
        assertEquals(failed, new DB(directory).findVideo(videoId).orElseThrow().extractedAudio());
    }

    @Test
    void retriesStartAfterVideoWriteFailure() throws Exception {
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        String videoId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        String oldAttempt = UUID.randomUUID().toString();
        String newAttempt = UUID.randomUUID().toString();
        ProcessingState done = new ProcessingState(ProcessingStatus.COMPLETED, 100, null, null, null);
        ProcessingState processing = new ProcessingState(ProcessingStatus.PROCESSING, 40, jobId, oldAttempt, null);
        Video video = new Video(1, videoId, "clip", "mp4", 1, new Dimensions(1920, 1080), 10.0, true,
                done, processing, Map.of());
        Job oldJob = new Job(jobId, videoId, JobType.EXTRACT_AUDIO, new JobParameters(null, null),
                ProcessingStatus.PROCESSING, true, "old-worker", oldAttempt, 1,
                Instant.now().minusSeconds(30), Instant.now().minusSeconds(60));
        store.save("videos.json", List.of(video));
        store.save("jobs.json", List.of(oldJob));
        DB db = new DB(directory);
        Path videoFile = directory.resolve("videos.json");
        String original = Files.readString(videoFile);
        Files.delete(videoFile);
        Files.createDirectory(videoFile);
        assertThrows(java.io.IOException.class, () -> db.startJob(jobId, "new-worker", 2, newAttempt,
                Instant.now().plusSeconds(30)));
        Files.delete(videoFile);
        Files.writeString(videoFile, original);
        db.startJob(jobId, "new-worker", 2, newAttempt, Instant.now().plusSeconds(30));
        db.updateProgress(jobId, "new-worker", newAttempt, 7, Instant.now().plusSeconds(30));
        assertEquals(newAttempt, db.findVideo(videoId).orElseThrow().extractedAudio().attemptId());
        assertEquals(7, db.findVideo(videoId).orElseThrow().extractedAudio().progress());
    }

    @Test
    void repairsMissingJobWithoutModifyingNewerTreatment() throws Exception {
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        String videoId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        ProcessingState done = new ProcessingState(ProcessingStatus.COMPLETED, 100, null, null, null);
        ProcessingState queued = new ProcessingState(ProcessingStatus.QUEUED, 0, jobId, null, null);
        Video video = new Video(1, videoId, "clip", "mp4", 1, new Dimensions(1920, 1080), 10.0, true,
                done, queued, Map.of());
        store.save("videos.json", List.of(video));
        store.save("jobs.json", List.of());
        DB db = new DB(directory);
        assertEquals(List.of(video), db.findAllVideos());
        assertThrows(UnsupportedOperationException.class, () -> db.findAllVideos().clear());
        JobParameters empty = new JobParameters(null, null);
        assertThrows(IllegalStateException.class, () -> db.failMissingJob(videoId, JobType.EXTRACT_AUDIO,
                empty, UUID.randomUUID().toString(), "MISSING_JOB"));
        db.failMissingJob(videoId, JobType.EXTRACT_AUDIO, empty, jobId, "MISSING_JOB");
        db.failMissingJob(videoId, JobType.EXTRACT_AUDIO, empty, jobId, "MISSING_JOB");
        DB reloaded = new DB(directory);
        assertEquals(ProcessingStatus.FAILED, reloaded.findFinalizedState(jobId).orElseThrow().status());
        assertTrue(reloaded.findFinalizedState(UUID.randomUUID().toString()).isEmpty());
    }

    @Test
    void recoversAfterJobWriteFailure() throws Exception {
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        store.save("videos.json", List.of());
        store.save("jobs.json", List.of());
        DB db = new DB(directory);
        String videoId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        ProcessingState done = new ProcessingState(ProcessingStatus.COMPLETED, 100, null, null, null);
        ProcessingState idle = new ProcessingState(ProcessingStatus.NOT_REQUESTED, 0, null, null, null);
        db.createVideo(new Video(1, videoId, "clip", "mp4", 1, new Dimensions(1920, 1080), 10.0, true, done, idle, Map.of()));
        Path jobsFile = directory.resolve("jobs.json");
        Files.delete(jobsFile);
        Files.createDirectory(jobsFile);
        Job job = new Job(jobId, videoId, JobType.RESIZE, new JobParameters(640, 360), ProcessingStatus.QUEUED,
                false, null, null, 0, null, Instant.now());
        assertThrows(java.io.IOException.class, () -> db.createJob(job));
        Files.delete(jobsFile);
        db.save();
        db.restoreQueuedState(jobId);
        DB restarted = new DB(directory);
        assertEquals(jobId, restarted.findVideo(videoId).orElseThrow().resizes().get("640x360").jobId());
        assertEquals(1, restarted.findActiveJobs().size());
    }

    @Test
    void acceptsOnlyOneConcurrentRequestForSameResize() throws Exception {
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        store.save("videos.json", List.of());
        store.save("jobs.json", List.of());
        DB db = new DB(directory);
        String videoId = UUID.randomUUID().toString();
        ProcessingState done = new ProcessingState(ProcessingStatus.COMPLETED, 100, null, null, null);
        ProcessingState idle = new ProcessingState(ProcessingStatus.NOT_REQUESTED, 0, null, null, null);
        db.createVideo(new Video(1, videoId, "clip", "mp4", 1, new Dimensions(1920, 1080), 10.0, true, done, idle, Map.of()));
        Callable<Boolean> submit = () -> {
            try {
                db.createJob(new Job(UUID.randomUUID().toString(), videoId, JobType.RESIZE,
                        new JobParameters(640, 360), ProcessingStatus.QUEUED, false, null, null, 0, null, Instant.now()));
                return true;
            } catch (IllegalStateException e) {
                return false;
            }
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var results = executor.invokeAll(List.of(submit, submit));
            assertEquals(1, results.stream().filter(result -> {
                try { return result.get(); } catch (Exception e) { throw new IllegalStateException(e); }
            }).count());
        }
        assertEquals(1, new DB(directory).findActiveJobs().size());
    }

    @Test
    void rejectsCorruptDataWithoutOverwritingIt() throws Exception {
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        store.save("videos.json", List.of());
        store.save("jobs.json", List.of());
        Files.writeString(directory.resolve("jobs.json"), "invalid");
        assertThrows(java.io.IOException.class, () -> new DB(directory));
        assertEquals("invalid", Files.readString(directory.resolve("jobs.json")));
    }

    @Test
    void persistsJobAndRejectsStaleAttempt() throws Exception {
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        store.save("videos.json", List.of());
        store.save("jobs.json", List.of());
        DB db = new DB(directory);
        String videoId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        String attempt = UUID.randomUUID().toString();
        ProcessingState done = new ProcessingState(ProcessingStatus.COMPLETED, 100, null, null, null);
        ProcessingState idle = new ProcessingState(ProcessingStatus.NOT_REQUESTED, 0, null, null, null);
        db.createVideo(new Video(1, videoId, "clip", "mp4", 1, new Dimensions(1920, 1080), 10.0, true, done, idle, Map.of()));
        db.createJob(new Job(jobId, videoId, JobType.RESIZE, new JobParameters(640, 360), ProcessingStatus.QUEUED, false, null, null, 0, null, Instant.now()));
        assertThrows(IllegalStateException.class, () -> db.createJob(new Job(UUID.randomUUID().toString(), videoId, JobType.RESIZE,
                new JobParameters(640, 360), ProcessingStatus.QUEUED, false, null, null, 0, null, Instant.now())));
        db.startJob(jobId, "worker", 1, attempt, Instant.now().plusSeconds(30));
        db.updateProgress(jobId, "worker", attempt, 45, Instant.now().plusSeconds(30));
        assertThrows(IllegalStateException.class, () -> db.updateProgress(jobId, "worker", UUID.randomUUID().toString(), 90, Instant.now().plusSeconds(30)));
        db.completeJob(jobId, "worker", attempt, null, null, null);
        db.completeJob(jobId, "worker", attempt, null, null, null);
        DB restarted = new DB(directory);
        assertEquals(ProcessingStatus.COMPLETED, restarted.findVideo(videoId).orElseThrow().resizes().get("640x360").status());
        assertEquals(0, restarted.findActiveJobs().size());
    }
}
