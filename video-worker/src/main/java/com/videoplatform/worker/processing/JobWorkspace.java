package com.videoplatform.worker.processing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;

public final class JobWorkspace implements AutoCloseable {
    private final Path directory;

    public JobWorkspace(Path base, String workerId, String jobId, String attemptId) throws IOException {
        UUID.fromString(jobId);
        UUID.fromString(attemptId);
        if (workerId == null || workerId.isBlank() || workerId.contains("/") || workerId.contains("\\") || workerId.contains("..")) {
            throw new IllegalArgumentException("Invalid worker identifier");
        }
        Path worker = base.toAbsolutePath().normalize().resolve(workerId);
        Files.createDirectories(worker);
        if (Files.isSymbolicLink(worker)) throw new IOException("Invalid workspace");
        Path job = worker.resolve(jobId);
        Files.createDirectories(job);
        if (Files.isSymbolicLink(job)) throw new IOException("Invalid workspace");
        directory = Files.createDirectory(job.resolve(attemptId));
    }

    public Path input() {
        return directory.resolve("input");
    }

    public Path output(String extension) {
        if (!extension.matches("[a-z0-9]+")) throw new IllegalArgumentException("Invalid output extension");
        return directory.resolve("output." + extension);
    }

    @Override
    public void close() throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
