package com.videoplatform.mainserver.storage;

import io.grpc.Status;
import java.io.IOException;

public final class StorageException extends IOException {
    private final Status.Code code;
    private final boolean temporary;

    public StorageException(Status.Code code, Throwable cause) {
        this(code, cause, code == Status.Code.UNAVAILABLE || code == Status.Code.DEADLINE_EXCEEDED
                || code == Status.Code.RESOURCE_EXHAUSTED);
    }

    public StorageException(Status.Code code, Throwable cause, boolean temporary) {
        super("Storage operation failed: " + code, cause);
        this.code = code;
        this.temporary = temporary;
    }

    public Status.Code code() {
        return code;
    }

    public boolean isTemporary() {
        return temporary;
    }
}
