package com.videoplatform.storage.files;

import com.videoplatform.contracts.grpc.storage.FileRef;
import java.io.OutputStream;
import java.nio.file.Path;

public final class UploadSession {
    final FileRef file;
    final Path target;
    final Path temporaryPath;
    final OutputStream outputStream;
    final Long expectedSize;
    long receivedBytes;
    boolean closed;

    UploadSession(FileRef file, Path target, Path temporaryPath, OutputStream outputStream, Long expectedSize) {
        this.file = file;
        this.target = target;
        this.temporaryPath = temporaryPath;
        this.outputStream = outputStream;
        this.expectedSize = expectedSize;
    }
}
