package com.videoplatform.mainserver.db.model;

public record User(int id, String name, String username, String passwordHash) {}
