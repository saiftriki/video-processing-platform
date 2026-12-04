package com.videoplatform.worker.processing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

public final class ProcessRunner {
    private static final int MAX_CAPTURE_BYTES = 1048576;

    public String run(List<String> arguments, Duration timeout) throws IOException {
        return run(arguments, timeout, null, Long.MAX_VALUE);
    }

    public String run(List<String> arguments, Duration timeout, Path outputFile, long maxBytes) throws IOException {
        return run(arguments, timeout, outputFile, maxBytes, null);
    }

    public String run(List<String> arguments, Duration timeout, Path outputFile, long maxBytes, Consumer<String> lines) throws IOException {
        if (arguments == null || arguments.isEmpty() || timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Invalid process arguments");
        }
        Process process = new ProcessBuilder(List.copyOf(arguments)).start();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var stdout = executor.submit(() -> readBounded(process.getInputStream(), true, lines));
            var stderr = executor.submit(() -> readBounded(process.getErrorStream(), false, null));
            try {
                long deadline = System.nanoTime() + timeout.toNanos();
                while (process.isAlive()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new IOException("Process timed out");
                    if (outputFile != null && Files.exists(outputFile) && Files.size(outputFile) > maxBytes) {
                        throw new MediaException("Media output exceeds limit");
                    }
                    process.waitFor(Math.min(TimeUnit.NANOSECONDS.toMillis(remaining) + 1, 100), TimeUnit.MILLISECONDS);
                }
                if (outputFile != null && Files.exists(outputFile) && Files.size(outputFile) > maxBytes) {
                    throw new MediaException("Media output exceeds limit");
                }
                String output = stdout.get(5, TimeUnit.SECONDS);
                String error = stderr.get(5, TimeUnit.SECONDS);
                if (process.exitValue() != 0) {
                    if (error.contains("No space left on device") || error.contains("Permission denied")) throw new IOException("Media process could not access local storage");
                    throw new MediaException("Media process failed");
                }
                return output;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                InterruptedIOException interrupted = new InterruptedIOException("Media process interrupted");
                interrupted.initCause(e);
                throw interrupted;
            } catch (ExecutionException | TimeoutException e) {
                throw new IOException("Failed to read process output", e);
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
                executor.shutdownNow();
            }
        }
    }

    private String readBounded(InputStream input, boolean rejectOverflow, Consumer<String> lines) throws IOException {
        try (input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            boolean overflow = false;
            StringBuilder line = new StringBuilder();
            while ((count = input.read(buffer)) != -1) {
                int available = MAX_CAPTURE_BYTES - output.size();
                if (available > 0) output.write(buffer, 0, Math.min(available, count));
                if (count > available) overflow = true;
                if (lines != null) {
                    for (int i = 0; i < count; i++) {
                        if (buffer[i] == '\n') {
                            lines.accept(line.toString());
                            line.setLength(0);
                        } else if (line.length() < 1024) {
                            line.append((char) (buffer[i] & 0xff));
                        }
                    }
                }
            }
            if (overflow && rejectOverflow) throw new IOException("Process output exceeds limit");
            return output.toString(StandardCharsets.UTF_8);
        }
    }
}
