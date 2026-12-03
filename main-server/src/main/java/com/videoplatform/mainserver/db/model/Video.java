package com.videoplatform.mainserver.db.model;

import java.util.Map;

public record Video(int id, String videoId, String name, String extension, int userId, Dimensions dimensions,
                    Double durationSeconds, Boolean hasAudio, ProcessingState analysis,
                    ProcessingState extractedAudio, Map<String, ProcessingState> resizes) {
    public Video {
        resizes = Map.copyOf(resizes);
    }
}
