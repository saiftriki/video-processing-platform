package com.videoplatform.mainserver.processing;

import com.videoplatform.contracts.grpc.jobcontrol.AttemptRef;
import com.videoplatform.contracts.grpc.jobcontrol.CompletionRequest;
import com.videoplatform.contracts.grpc.jobcontrol.FailureRequest;
import com.videoplatform.contracts.grpc.jobcontrol.ProgressRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartDecision;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobRequest;
import com.videoplatform.contracts.grpc.storage.FileInfo;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.grpc.storage.FileRequest;
import com.videoplatform.contracts.grpc.storage.StorageServiceGrpc;
import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.mainserver.config.StorageConfig;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.JsonFileStore;
import com.videoplatform.mainserver.db.model.Dimensions;
import com.videoplatform.mainserver.db.model.Job;
import com.videoplatform.mainserver.db.model.ProcessingState;
import com.videoplatform.mainserver.db.model.ProcessingStatus;
import com.videoplatform.mainserver.db.model.User;
import com.videoplatform.mainserver.db.model.Video;
import com.videoplatform.mainserver.processing.jms.JobPublisher;
import com.videoplatform.mainserver.storage.StorageClient;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import jakarta.jms.ConnectionFactory;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JobManagerTest {
    @TempDir Path directory;

    @Test
    void deduplicatesAttemptsAndRejectsMissingResult() throws Exception {
        String videoId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        ProcessingState queued = new ProcessingState(ProcessingStatus.QUEUED, 0, jobId, null, null);
        DB db = database(videoId, queued);
        Job job = new Job(jobId, videoId, JobType.EXTRACT_AUDIO, new JobParameters(null, null),
                ProcessingStatus.QUEUED, true, null, null, 0, null, Instant.now());
        JsonFileStore store = new JsonFileStore(directory);
        store.save("jobs.json", List.of(job));
        db.update();
        Server server = NettyServerBuilder.forPort(0).addService(new StorageServiceGrpc.StorageServiceImplBase() {
            @Override public void getFileInfo(FileRequest request, StreamObserver<FileInfo> observer) {
                observer.onError(Status.NOT_FOUND.asRuntimeException());
            }
        }).build().start();
        try (StorageClient storage = client(server.getPort()); JobPublisher publisher = publisher()) {
            JobManager manager = new JobManager(db, publisher, storage, 30);
            StartJobRequest start = StartJobRequest.newBuilder().setJobId(jobId).setWorkerId("worker-a").setDeliveryCount(1).build();
            var accepted = manager.startJob(start);
            assertEquals(StartDecision.EXECUTE, accepted.getDecision());
            assertEquals(accepted.getAttemptId(), manager.startJob(start).getAttemptId());
            assertEquals(StartDecision.BUSY, manager.startJob(start.toBuilder().setWorkerId("worker-b").build()).getDecision());
            AttemptRef attempt = AttemptRef.newBuilder().setJobId(jobId).setWorkerId("worker-a").setAttemptId(accepted.getAttemptId()).build();
            var stale = attempt.toBuilder().setAttemptId(UUID.randomUUID().toString()).build();
            assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(StatusRuntimeException.class,
                    () -> manager.updateProgress(ProgressRequest.newBuilder().setAttempt(stale).setProgress(50).build())).getStatus().getCode());
            FileRef output = FileRef.newBuilder().setVideoId(videoId).setFilename("audio.mp3").build();
            assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(StatusRuntimeException.class,
                    () -> manager.completeJob(CompletionRequest.newBuilder().setAttempt(attempt).setOutput(output).build())).getStatus().getCode());
            assertEquals(ProcessingStatus.PROCESSING, db.findVideo(videoId).orElseThrow().extractedAudio().status());
            FailureRequest failure = FailureRequest.newBuilder().setAttempt(attempt).setErrorCode("ENCODING_FAILED").build();
            assertTrue(manager.failJob(failure).getAccepted());
            assertTrue(manager.failJob(failure).getAccepted());
            assertEquals(StartDecision.ALREADY_FINALIZED, manager.startJob(start).getDecision());
        } finally {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void recoveryMarksMissingAudioJobFailed() throws Exception {
        String videoId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        ProcessingState queued = new ProcessingState(ProcessingStatus.QUEUED, 0, jobId, null, null);
        DB db = database(videoId, queued);
        try (StorageClient storage = client(1); JobPublisher publisher = publisher()) {
            JobManager manager = new JobManager(db, publisher, storage, 1);
            try (JobRecovery recovery = new JobRecovery(db, manager, storage, 1, 5)) {
                recovery.recover();
            }
            assertEquals(ProcessingStatus.FAILED, new DB(directory).findVideo(videoId).orElseThrow().extractedAudio().status());
            assertEquals("MISSING_JOB", db.findVideo(videoId).orElseThrow().extractedAudio().error());
        }
    }

    private DB database(String videoId, ProcessingState audio) throws Exception {
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        ProcessingState done = new ProcessingState(ProcessingStatus.COMPLETED, 100, null, null, null);
        Video video = new Video(1, videoId, "clip", "mp4", 1, new Dimensions(1920, 1080), 10.0,
                true, done, audio, Map.of());
        store.save("videos.json", List.of(video));
        store.save("jobs.json", List.of());
        return new DB(directory);
    }

    private StorageClient client(int port) {
        return new StorageClient(new StorageConfig("127.0.0.1", port, 2147483648L, 65536, 1048576, 2, 10));
    }

    private JobPublisher publisher() {
        ConnectionFactory factory = (ConnectionFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ConnectionFactory.class}, (proxy, method, args) -> {
                    throw new UnsupportedOperationException("Unexpected publication");
                });
        return new JobPublisher(factory, null, null, "video.jobs");
    }
}
