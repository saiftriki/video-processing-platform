package com.videoplatform.mainserver.config;

public record StorageConfig(
        String host,
        int port,
        long maxFileSizeBytes,
        int chunkSizeBytes,
        int maxInboundMessageSize,
        long unaryTimeoutSeconds,
        long transferTimeoutSeconds
) {
    public StorageConfig {
        if (host == null || host.isBlank() || port < 1 || port > 65535
                || maxFileSizeBytes <= 0 || maxFileSizeBytes > 2147483648L
                || chunkSizeBytes <= 0 || chunkSizeBytes > 65536
                || maxInboundMessageSize <= 0 || unaryTimeoutSeconds <= 0 || transferTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("Invalid storage configuration");
        }
    }
}
