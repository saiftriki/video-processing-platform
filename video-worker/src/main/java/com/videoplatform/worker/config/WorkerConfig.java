package com.videoplatform.worker.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;

public record WorkerConfig(String workerId, Path tempDirectory, long progressIntervalMillis, long processTimeoutSeconds,
                           long busyWaitSeconds, long maxOutputSizeBytes, String ffmpegExecutable, String ffprobeExecutable,
                           int ffmpegThreads, String brokerUrl, String queueName, int consumerWindowSize,
                           String jobControlHost, int jobControlPort, StorageConfig storageConfig) {
    public WorkerConfig {
        if (workerId == null || workerId.isBlank() || workerId.contains("/") || workerId.contains("\\") || workerId.contains("..")
                || tempDirectory == null || progressIntervalMillis < 1 || processTimeoutSeconds < 1 || busyWaitSeconds < 1
                || maxOutputSizeBytes < 1 || maxOutputSizeBytes > 2147483648L || ffmpegExecutable == null || ffmpegExecutable.isBlank()
                || ffprobeExecutable == null || ffprobeExecutable.isBlank() || ffmpegThreads < 1 || brokerUrl == null || brokerUrl.isBlank()
                || queueName == null || queueName.isBlank() || consumerWindowSize != 0 || jobControlHost == null || jobControlHost.isBlank()
                || jobControlPort < 1 || jobControlPort > 65535 || storageConfig == null) {
            throw new IllegalArgumentException("Invalid worker configuration");
        }
    }

    public static WorkerConfig load(Path external) throws IOException {
        Properties properties = new Properties();
        try (InputStream input = WorkerConfig.class.getResourceAsStream("/application.properties")) {
            if (input == null) throw new IOException("Worker defaults missing");
            properties.load(input);
        }
        if (external != null) {
            try (InputStream input = Files.newInputStream(external)) { properties.load(input); }
        }
        for (String key : properties.stringPropertyNames()) {
            String value = System.getenv(key.replace('.', '_').toUpperCase(Locale.ROOT));
            if (value != null) properties.setProperty(key, value);
        }
        String id = properties.getProperty("worker.id");
        if ("auto".equals(id)) id = UUID.randomUUID().toString();
        else id = id + "-" + UUID.randomUUID();
        long maxSize = Long.parseLong(properties.getProperty("worker.maxOutputSizeBytes"));
        StorageConfig storage = new StorageConfig(properties.getProperty("storage.host"), Integer.parseInt(properties.getProperty("storage.port")),
                2147483648L, Integer.parseInt(properties.getProperty("storage.chunkSizeBytes")), Integer.parseInt(properties.getProperty("grpc.maxInboundMessageSize")),
                Long.parseLong(properties.getProperty("grpc.unaryTimeoutSeconds")), Long.parseLong(properties.getProperty("grpc.transferTimeoutSeconds")));
        return new WorkerConfig(id, Path.of(properties.getProperty("worker.tempDirectory")), Long.parseLong(properties.getProperty("worker.progressIntervalMillis")),
                Long.parseLong(properties.getProperty("worker.processTimeoutSeconds")), Long.parseLong(properties.getProperty("worker.busyWaitSeconds")), maxSize,
                properties.getProperty("ffmpeg.executable"), properties.getProperty("ffprobe.executable"), Integer.parseInt(properties.getProperty("ffmpeg.threads")),
                properties.getProperty("jms.broker.url"), properties.getProperty("jms.queue.name"), Integer.parseInt(properties.getProperty("jms.consumerWindowSize")),
                properties.getProperty("job.control.host"), Integer.parseInt(properties.getProperty("job.control.port")), storage);
    }
}
