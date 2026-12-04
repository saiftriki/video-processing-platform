package com.videoplatform.worker;

import com.videoplatform.worker.config.WorkerConfig;
import com.videoplatform.worker.grpc.JobControlClient;
import com.videoplatform.worker.grpc.StorageClient;
import com.videoplatform.worker.jms.JobConsumer;
import com.videoplatform.worker.processing.JobExecutor;
import com.videoplatform.worker.processing.MediaProcessor;
import com.videoplatform.worker.processing.ProcessRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;

public final class VideoWorker {
    private VideoWorker() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0 && (args.length != 2 || !"--config".equals(args[0]))) {
            throw new IllegalArgumentException("Expected --config <path>");
        }
        WorkerConfig config = WorkerConfig.load(args.length == 0 ? null : Path.of(args[1]));
        String username = System.getenv("JMS_USERNAME");
        String password = System.getenv("JMS_PASSWORD");
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new IllegalArgumentException("Broker credentials are required");
        }
        ProcessRunner runner = new ProcessRunner();
        checkEnvironment(config, runner);
        MediaProcessor media = new MediaProcessor(config.ffmpegExecutable(), config.ffprobeExecutable(), config.ffmpegThreads(),
                Duration.ofSeconds(config.processTimeoutSeconds()), runner, config.maxOutputSizeBytes());
        try (JobControlClient control = new JobControlClient(config.jobControlHost(), config.jobControlPort(),
                config.storageConfig().maxInboundMessageSize(), config.storageConfig().unaryTimeoutSeconds());
             StorageClient storage = new StorageClient(config.storageConfig());
             ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory(config.brokerUrl())) {
            factory.setConsumerWindowSize(0);
            JobExecutor executor = new JobExecutor(config, control, storage, media);
            try (JobConsumer consumer = new JobConsumer(config, factory, control, executor, username, password)) {
                Thread workerThread = Thread.currentThread();
                Thread shutdown = new Thread(() -> {
                    consumer.close();
                    try {
                        workerThread.join(30000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (workerThread.isAlive()) {
                        storage.close();
                        control.close();
                    }
                }, "worker-shutdown");
                Runtime.getRuntime().addShutdownHook(shutdown);
                try {
                    consumer.run();
                } finally {
                    try {
                        Runtime.getRuntime().removeShutdownHook(shutdown);
                    } catch (IllegalStateException e) {
                        // shutdown is already in progress
                    }
                }
            }
        }
    }

    private static void checkEnvironment(WorkerConfig config, ProcessRunner runner) throws IOException {
        Files.createDirectories(config.tempDirectory());
        if (!Files.isWritable(config.tempDirectory()) || Files.getFileStore(config.tempDirectory()).getUsableSpace() < 4294967296L) {
            throw new IOException("Temporary storage is not available or has insufficient space");
        }
        Duration timeout = Duration.ofSeconds(10);
        runner.run(List.of(config.ffprobeExecutable(), "-version"), timeout);
        String encoders = runner.run(List.of(config.ffmpegExecutable(), "-hide_banner", "-encoders"), timeout);
        if (!encoders.contains("libx264") || !encoders.contains("libmp3lame")
                || !encoders.contains("aac") || !encoders.contains("mjpeg")) {
            throw new IOException("Required media encoders are unavailable");
        }
    }
}
