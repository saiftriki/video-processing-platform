package com.videoplatform.worker.processing;

import com.google.protobuf.ByteString;
import com.videoplatform.contracts.grpc.jobcontrol.CompletionRequest;
import com.videoplatform.contracts.grpc.jobcontrol.JobControlServiceGrpc;
import com.videoplatform.contracts.grpc.jobcontrol.JobResponse;
import com.videoplatform.contracts.grpc.jobcontrol.ProgressRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobResponse;
import com.videoplatform.contracts.grpc.storage.FileChunk;
import com.videoplatform.contracts.grpc.storage.FileInfo;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.grpc.storage.FileRequest;
import com.videoplatform.contracts.grpc.storage.StorageServiceGrpc;
import com.videoplatform.contracts.grpc.storage.UploadChunk;
import com.videoplatform.contracts.grpc.storage.UploadResponse;
import com.videoplatform.contracts.jms.JobMessage;
import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.worker.config.StorageConfig;
import com.videoplatform.worker.config.WorkerConfig;
import com.videoplatform.worker.grpc.JobControlClient;
import com.videoplatform.worker.grpc.StorageClient;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobExecutorTest {
    @TempDir Path directory;

    @Test
    void analyzesAndPublishesBeforeCompleting() throws Exception {
        ProcessRunner runner = new ProcessRunner();
        Path source = directory.resolve("source.mp4");
        runner.run(List.of("ffmpeg", "-hide_banner", "-nostdin", "-n", "-f", "lavfi", "-i",
                "testsrc=size=640x480:rate=5", "-t", "1", "-c:v", "libx264", "-pix_fmt", "yuv420p", source.toString()), Duration.ofSeconds(30));
        byte[] original = Files.readAllBytes(source);
        String videoId = UUID.randomUUID().toString();
        FileRef input = FileRef.newBuilder().setVideoId(videoId).setFilename("original.mp4").build();
        FileRef output = FileRef.newBuilder().setVideoId(videoId).setFilename("thumbnail.jpg").build();
        class Storage extends StorageServiceGrpc.StorageServiceImplBase {
            byte[] uploaded;
            @Override public void getFileInfo(FileRequest request, StreamObserver<FileInfo> observer) {
                observer.onNext(FileInfo.newBuilder().setFile(input).setSizeBytes(original.length).setContentType("video/mp4").build());
                observer.onCompleted();
            }
            @Override public void downloadFile(FileRequest request, StreamObserver<FileChunk> observer) {
                observer.onNext(FileChunk.newBuilder().setData(ByteString.copyFrom(original)).build());
                observer.onCompleted();
            }
            @Override public StreamObserver<UploadChunk> uploadFile(StreamObserver<UploadResponse> observer) {
                return new StreamObserver<>() {
                    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    @Override public void onNext(UploadChunk chunk) { if (chunk.hasData()) bytes.writeBytes(chunk.getData().toByteArray()); }
                    @Override public void onError(Throwable error) { }
                    @Override public void onCompleted() {
                        uploaded = bytes.toByteArray();
                        observer.onNext(UploadResponse.newBuilder().setInfo(FileInfo.newBuilder().setFile(output)
                                .setSizeBytes(uploaded.length).setContentType("image/jpeg")).build());
                        observer.onCompleted();
                    }
                };
            }
        }
        Storage storageService = new Storage();
        class Control extends JobControlServiceGrpc.JobControlServiceImplBase {
            CompletionRequest completion;
            @Override public void updateProgress(ProgressRequest request, StreamObserver<JobResponse> observer) {
                observer.onNext(JobResponse.newBuilder().setAccepted(true).build());
                observer.onCompleted();
            }
            @Override public void completeJob(CompletionRequest request, StreamObserver<JobResponse> observer) {
                assertNotNull(storageService.uploaded);
                completion = request;
                observer.onNext(JobResponse.newBuilder().setAccepted(true).build());
                observer.onCompleted();
            }
        }
        Control controlService = new Control();
        Server server = NettyServerBuilder.forPort(0).addService(storageService).addService(controlService).build().start();
        StorageConfig storageConfig = new StorageConfig("localhost", server.getPort(), 2147483648L, 65536, 1048576, 5, 30);
        WorkerConfig config = new WorkerConfig("worker", directory.resolve("work"), 100, 30, 35, 2147483648L,
                "ffmpeg", "ffprobe", 4, "tcp://localhost:61616", "video.jobs", 0, "localhost", server.getPort(), storageConfig);
        try (StorageClient storage = new StorageClient(storageConfig);
             JobControlClient control = new JobControlClient("localhost", server.getPort(), 1048576, 5)) {
            JobExecutor executor = new JobExecutor(config, control, storage, new MediaProcessor("ffmpeg", "ffprobe", 4, Duration.ofSeconds(30), runner));
            JobMessage job = new JobMessage(UUID.randomUUID().toString(), videoId, JobType.ANALYZE_VIDEO, new JobParameters(null, null));
            StartJobResponse auth = StartJobResponse.newBuilder().setAttemptId(UUID.randomUUID().toString())
                    .setOriginal(input).setOutput(output).setLeaseSeconds(30).build();
            assertTrue(executor.execute(job, auth, System.nanoTime()));
            assertEquals(640, controlService.completion.getAnalysis().getWidth());
            assertEquals(output, controlService.completion.getAnalysis().getThumbnail());
            assertTrue(storageService.uploaded.length > 0);
        } finally {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
