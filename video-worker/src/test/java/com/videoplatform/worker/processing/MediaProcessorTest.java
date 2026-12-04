package com.videoplatform.worker.processing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MediaProcessorTest {
    @TempDir Path directory;

    @Test
    void processesVideoAndAudio() throws Exception {
        ProcessRunner runner = new ProcessRunner();
        Duration timeout = Duration.ofSeconds(30);
        Path original = directory.resolve("original.mp4");
        runner.run(List.of("ffmpeg", "-hide_banner", "-nostdin", "-n", "-f", "lavfi", "-i", "testsrc=size=640x480:rate=5", "-f", "lavfi", "-i", "sine=frequency=440", "-t", "1", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", original.toString()), timeout);
        MediaProcessor processor = new MediaProcessor("ffmpeg", "ffprobe", 4, timeout, runner);
        assertTrue(processor.probe(original).hasAudio());
        Path thumbnail = directory.resolve("thumbnail.jpg");
        Path resized = directory.resolve("320x240.mp4");
        Path audio = directory.resolve("audio.mp3");
        processor.createThumbnail(original, thumbnail);
        processor.resize(original, resized, 320, 240);
        processor.extractAudio(original, audio);
        assertEquals(320, processor.probe(resized).width());
        assertEquals(240, processor.probe(resized).height());
        assertTrue(Files.size(thumbnail) > 0);
        assertTrue(Files.size(audio) > 0);
    }

    @Test
    void rejectsCorruptInputAndOversizedOutput() throws Exception {
        Path invalid = directory.resolve("invalid.mp4");
        Files.writeString(invalid, "invalid video");
        ProcessRunner runner = new ProcessRunner();
        MediaProcessor processor = new MediaProcessor("ffmpeg", "ffprobe", 4, Duration.ofSeconds(30), runner);
        assertThrows(IOException.class, () -> processor.probe(invalid));

        Path original = directory.resolve("original.mp4");
        runner.run(List.of("ffmpeg", "-hide_banner", "-nostdin", "-n", "-f", "lavfi", "-i",
                "testsrc=size=640x480:rate=5", "-t", "1", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                original.toString()), Duration.ofSeconds(30));
        MediaProcessor limited = new MediaProcessor("ffmpeg", "ffprobe", 4, Duration.ofSeconds(30), runner, 10);
        assertThrows(IOException.class, () -> limited.createThumbnail(original, directory.resolve("thumbnail.jpg")));
        assertThrows(IllegalArgumentException.class, () -> processor.resize(original, directory.resolve("output.mp4"), 641, 240));
        assertThrows(IOException.class, () -> processor.extractAudio(original, directory.resolve("audio.mp3")));
    }
}
