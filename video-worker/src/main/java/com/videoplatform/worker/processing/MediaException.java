package com.videoplatform.worker.processing;

import java.io.IOException;

public final class MediaException extends IOException {
    public MediaException(String message) {
        super(message);
    }
}
