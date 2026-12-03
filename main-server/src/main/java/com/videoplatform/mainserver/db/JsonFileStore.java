package com.videoplatform.mainserver.db;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

public final class JsonFileStore {
    private static final Logger LOGGER = Logger.getLogger(JsonFileStore.class.getName());
    private static final Set<String> NAMES = Set.of("sessions.json", "users.json", "videos.json", "jobs.json");
    private final Path directory;
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);

    public JsonFileStore(Path dataDirectory) {
        directory = dataDirectory;
    }

    public <T> List<T> load(String filename, Class<T> type) throws IOException {
        checkName(filename);
        List<T> result = mapper.readValue(directory.resolve(filename).toFile(),
                mapper.getTypeFactory().constructCollectionType(List.class, type));
        if (result == null) throw new IOException("Expected a JSON array in " + filename);
        return result;
    }

    public <T> void save(String filename, Collection<T> data) throws IOException {
        checkName(filename);
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, ".db-", ".tmp");
        try {
            mapper.writeValue(temporary.toFile(), data);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            try {
                Files.move(temporary, directory.resolve(filename), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                LOGGER.warning("Atomic replacement unavailable for " + filename);
                Files.move(temporary, directory.resolve(filename), StandardCopyOption.REPLACE_EXISTING);
            }
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            } catch (UnsupportedOperationException | IOException e) {
                LOGGER.warning("Directory synchronization unavailable: " + e.getMessage());
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void checkName(String filename) {
        if (!NAMES.contains(filename)) {
            throw new IllegalArgumentException("Invalid data file");
        }
    }
}
