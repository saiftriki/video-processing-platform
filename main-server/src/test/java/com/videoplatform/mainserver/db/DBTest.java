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

class DBTest {
    @TempDir Path directory;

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
