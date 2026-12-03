package com.videoplatform.mainserver.db.model;

import java.time.Instant;

public record Session(String token, int userId, Instant expiresAt) {}
