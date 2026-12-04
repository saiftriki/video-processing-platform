package com.videoplatform.worker.processing;

public record MediaMetadata(int width, int height, double durationSeconds, boolean hasAudio) {
}
