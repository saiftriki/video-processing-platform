package com.videoplatform.storage.files;

import com.videoplatform.contracts.grpc.storage.FileRef;
import io.grpc.Status;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

public final class FilePathResolver {
    private final Path root;
    private static final Set<String> NAMES = Set.of("original.mp4", "original.mov", "thumbnail.jpg", "audio.mp3");

    public FilePathResolver(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public Path resolve(FileRef file) {
        String id = file.getVideoId();
        String name = file.getFilename();
        try {
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException();
            if (!NAMES.contains(name) && !validResize(name)) throw new IllegalArgumentException();
            Path result = root.resolve(id).resolve(name).normalize();
            if (!result.startsWith(root)) throw new IllegalArgumentException();
            checkLinks(result);
            return result;
        } catch (IllegalArgumentException e) {
            throw Status.INVALID_ARGUMENT.withDescription("Invalid file reference").asRuntimeException();
        }
    }

    public void checkLinks(Path path) {
        Path current = path.toAbsolutePath().getRoot();
        for (Path part : path.toAbsolutePath()) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw Status.INVALID_ARGUMENT.withDescription("Symbolic link not allowed").asRuntimeException();
        }
    }

    private boolean validResize(String name) {
        if (!name.matches("[1-9][0-9]*x[1-9][0-9]*\\.mp4")) return false;
        try {
            String[] parts = name.substring(0, name.length() - 4).split("x");
            return Integer.parseInt(parts[0]) % 2 == 0 && Integer.parseInt(parts[1]) % 2 == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
