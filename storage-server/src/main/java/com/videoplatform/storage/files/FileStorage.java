package com.videoplatform.storage.files;

import com.videoplatform.contracts.grpc.storage.FileInfo;
import com.videoplatform.contracts.grpc.storage.FileRef;
import io.grpc.Status;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class FileStorage {
    private final Path root;
    private final Path temporaryDirectory;
    private final long maxSize;
    private final int chunkSize;
    private final FilePathResolver resolver;
    private final ConcurrentHashMap<Path, Integer> reservations = new ConcurrentHashMap<>();

    public FileStorage(Path root, long maxSize, int chunkSize) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.temporaryDirectory = this.root.resolve(".tmp");
        this.maxSize = maxSize;
        this.chunkSize = chunkSize;
        this.resolver = new FilePathResolver(this.root);
        resolver.checkLinks(this.root);
        Files.createDirectories(this.root);
        resolver.checkLinks(temporaryDirectory);
        Files.createDirectories(temporaryDirectory);
        try (var entries = Files.newDirectoryStream(temporaryDirectory, "upload-*.part")) {
            for (Path path : entries) {
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Files.delete(path);
            }
        }
    }

    private void reserve(Path path, boolean exclusive) {
        AtomicBoolean acquired = new AtomicBoolean();
        reservations.compute(path, (key, value) -> {
            if (value == null) { acquired.set(true); return exclusive ? -1 : 1; }
            if (!exclusive && value > 0) { acquired.set(true); return value + 1; }
            return value;
        });
        if (!acquired.get()) throw Status.FAILED_PRECONDITION.withDescription("File is busy").asRuntimeException();
    }

    private void release(Path path) {
        reservations.compute(path, (key, value) -> value == null || value <= 1 ? null : value - 1);
    }

    public UploadSession beginUpload(FileRef file, Long expectedSize) throws IOException {
        if (expectedSize != null && expectedSize <= 0) throw Status.INVALID_ARGUMENT.withDescription("Invalid size").asRuntimeException();
        if (expectedSize != null && expectedSize > maxSize) throw Status.RESOURCE_EXHAUSTED.withDescription("File too large").asRuntimeException();
        Path target = resolver.resolve(file);
        reserve(target, true);
        try {
            resolver.checkLinks(target);
            resolver.checkLinks(temporaryDirectory);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw Status.ALREADY_EXISTS.withDescription("File exists").asRuntimeException();
            Path temp = Files.createTempFile(temporaryDirectory, "upload-", ".part");
            try {
                return new UploadSession(file, target, temp, Files.newOutputStream(temp, StandardOpenOption.WRITE), expectedSize);
            } catch (IOException e) {
                Files.deleteIfExists(temp);
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            release(target);
            throw e;
        }
    }

    public void writeChunk(UploadSession session, byte[] bytes) throws IOException {
        synchronized (session) {
        if (session.closed) throw new IllegalStateException("Upload closed");
        if (bytes.length == 0 || bytes.length > chunkSize) throw Status.INVALID_ARGUMENT.withDescription("Invalid chunk").asRuntimeException();
        if (bytes.length > maxSize - session.receivedBytes) throw Status.RESOURCE_EXHAUSTED.withDescription("File too large").asRuntimeException();
        session.outputStream.write(bytes);
        session.receivedBytes += bytes.length;
        }
    }

    public FileInfo completeUpload(UploadSession session) throws IOException {
        synchronized (session) {
        if (session.closed) throw new IllegalStateException("Upload closed");
        if (session.receivedBytes == 0 || (session.expectedSize != null && session.receivedBytes != session.expectedSize))
            throw Status.INVALID_ARGUMENT.withDescription("Incorrect file size").asRuntimeException();
        session.outputStream.close();
        resolver.checkLinks(session.target);
        Files.createDirectories(session.target.getParent());
        resolver.checkLinks(session.target);
        if (Files.exists(session.target, LinkOption.NOFOLLOW_LINKS)) throw Status.ALREADY_EXISTS.withDescription("File exists").asRuntimeException();
        Files.move(session.temporaryPath, session.target, StandardCopyOption.ATOMIC_MOVE);
        session.closed = true;
        release(session.target);
        return info(session.file, session.receivedBytes);
        }
    }

    public void abortUpload(UploadSession session) throws IOException {
        if (session == null) return;
        synchronized (session) {
        if (session.closed) return;
        session.closed = true;
        try {
            session.outputStream.close();
        } finally {
            try { Files.deleteIfExists(session.temporaryPath); } finally { release(session.target); }
        }
        }
    }

    public InputStream openDownload(FileRef file) throws IOException {
        Path path = resolver.resolve(file);
        reserve(path, false);
        try {
            requireFile(path);
            InputStream input = Files.newInputStream(path);
            return new FilterInputStream(input) {
                private final AtomicBoolean closed = new AtomicBoolean();
                @Override public void close() throws IOException {
                    if (closed.compareAndSet(false, true)) {
                        try { super.close(); } finally { release(path); }
                    }
                }
            };
        } catch (IOException | RuntimeException e) {
            release(path);
            throw e;
        }
    }

    public FileInfo getFileInfo(FileRef file) throws IOException {
        Path path = resolver.resolve(file);
        reserve(path, false);
        try { requireFile(path); return info(file, Files.size(path)); } finally { release(path); }
    }

    public boolean deleteFile(FileRef file) throws IOException {
        Path path = resolver.resolve(file);
        reserve(path, true);
        try {
            resolver.checkLinks(path);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false;
            requireFile(path);
            return Files.deleteIfExists(path);
        } finally { release(path); }
    }

    private void requireFile(Path path) {
        resolver.checkLinks(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw Status.NOT_FOUND.withDescription("File not found").asRuntimeException();
    }

    private FileInfo info(FileRef file, long size) {
        String name = file.getFilename();
        String mime = name.endsWith(".mov") ? "video/quicktime" : name.endsWith(".jpg") ? "image/jpeg"
                : name.endsWith(".mp3") ? "audio/mpeg" : "video/mp4";
        return FileInfo.newBuilder().setFile(file).setSizeBytes(size).setContentType(mime).build();
    }
}
