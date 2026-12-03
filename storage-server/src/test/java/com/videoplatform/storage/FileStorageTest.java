package com.videoplatform.storage;

import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.storage.files.FileStorage;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileStorageTest {
    @TempDir Path directory;

    @Test void publishesCompleteFilesAndCoordinatesAccess() throws Exception {
        FileStorage storage = new FileStorage(directory, 12, 8);
        FileRef file = FileRef.newBuilder().setVideoId(UUID.randomUUID().toString()).setFilename("original.mp4").build();
        var upload = storage.beginUpload(file, 5L);
        storage.writeChunk(upload, new byte[]{1, 2, 3, 4, 5});
        assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(StatusRuntimeException.class, () -> storage.beginUpload(file, 5L)).getStatus().getCode());
        storage.completeUpload(upload);
        assertEquals(5, storage.getFileInfo(file).getSizeBytes());
        try (var input = storage.openDownload(file)) {
            assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(StatusRuntimeException.class, () -> storage.deleteFile(file)).getStatus().getCode());
            assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, input.readAllBytes());
        }
        assertEquals(Status.Code.ALREADY_EXISTS, assertThrows(StatusRuntimeException.class, () -> storage.beginUpload(file, 5L)).getStatus().getCode());
        assertTrue(storage.deleteFile(file));
        assertFalse(storage.deleteFile(file));
    }

    @Test void rejectsInvalidFilesAndCleansUp() throws Exception {
        FileStorage storage = new FileStorage(directory, 8, 4);
        String videoId = UUID.randomUUID().toString();
        FileRef file = FileRef.newBuilder().setVideoId(videoId).setFilename("original.mov").build();
        var upload = storage.beginUpload(file, 5L);
        storage.writeChunk(upload, new byte[]{1, 2});
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class, () -> storage.completeUpload(upload)).getStatus().getCode());
        storage.abortUpload(upload);
        assertFalse(Files.exists(directory.resolve(videoId).resolve("original.mov")));
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                () -> storage.getFileInfo(file.toBuilder().setFilename("../original.mov").build())).getStatus().getCode());
        var second = storage.beginUpload(file, null);
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class, () -> storage.writeChunk(second, new byte[5])).getStatus().getCode());
        storage.abortUpload(second);
    }
}
