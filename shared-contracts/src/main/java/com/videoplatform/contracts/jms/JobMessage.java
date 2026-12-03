package com.videoplatform.contracts.jms;

public record JobMessage(String jobId, String videoId, JobType type, JobParameters parameters) {
}
