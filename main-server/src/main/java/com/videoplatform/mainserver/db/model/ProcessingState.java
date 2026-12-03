package com.videoplatform.mainserver.db.model;

public record ProcessingState(ProcessingStatus status, int progress, String jobId, String attemptId, String error) {}
