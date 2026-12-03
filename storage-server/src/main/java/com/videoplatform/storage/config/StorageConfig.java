package com.videoplatform.storage.config;

import java.nio.file.Path;

public record StorageConfig(String bindHost, int port, Path storageDirectory, long maxFileSizeBytes,
                            int chunkSizeBytes, int threadPoolSize, int maxConcurrentTransfers, int maxInboundMessageSize) {
    public StorageConfig {
        if (bindHost == null || bindHost.isBlank() || port < 1 || port > 65535 || storageDirectory == null
                || maxFileSizeBytes < 1 || maxFileSizeBytes > 2147483648L || chunkSizeBytes < 1 || chunkSizeBytes > 65536
                || threadPoolSize < 1 || maxConcurrentTransfers < 1 || maxInboundMessageSize < 1)
            throw new IllegalArgumentException("Invalid storage configuration");
    }
}
