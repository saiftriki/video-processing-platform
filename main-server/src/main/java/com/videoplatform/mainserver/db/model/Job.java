package com.videoplatform.mainserver.db.model;

import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import java.time.Instant;

public record Job(String id, String videoId, JobType type, JobParameters parameters, ProcessingStatus status,
                  boolean published, String workerId, String attemptId, int deliveryCount,
                  Instant leaseExpiresAt, Instant createdAt) {}
