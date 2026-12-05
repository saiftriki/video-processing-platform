package com.videoplatform.worker.processing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.IntConsumer;

public final class MediaProcessor {
    private final String ffmpeg;
    private final String ffprobe;
    private final int threads;
    private final Duration timeout;
    private final ProcessRunner runner;
    private final long maxOutputSize;
    private final ObjectMapper mapper = new ObjectMapper();

    public MediaProcessor(String ffmpeg, String ffprobe, int threads, Duration timeout, ProcessRunner runner) {
        this(ffmpeg, ffprobe, threads, timeout, runner, 2147483648L);
    }

    public MediaProcessor(String ffmpeg, String ffprobe, int threads, Duration timeout, ProcessRunner runner, long maxOutputSize) {
        if (ffmpeg == null || ffmpeg.isBlank() || ffprobe == null || ffprobe.isBlank() || threads < 1 || timeout == null || runner == null)
            throw new IllegalArgumentException("Invalid media configuration");
        if (maxOutputSize < 1) throw new IllegalArgumentException("Invalid output size");
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
        this.threads = threads;
        this.timeout = timeout;
        this.runner = runner;
        this.maxOutputSize = maxOutputSize;
    }

    public MediaMetadata probe(Path input) throws IOException {
        JsonNode root = inspect(input);
        boolean supported = false;
        for (String format : root.path("format").path("format_name").asText().split(",")) {
            if (format.equals("mp4") || format.equals("mov")) supported = true;
        }
        if (!supported) throw new MediaException("Invalid video container");
        int width = 0;
        int height = 0;
        boolean audio = false;
        for (JsonNode stream : root.path("streams")) {
            String type = stream.path("codec_type").asText();
            if ("audio".equals(type)) audio = true;
            if ("video".equals(type) && width == 0 && stream.path("disposition").path("attached_pic").asInt() == 0) {
                width = stream.path("width").asInt();
                height = stream.path("height").asInt();
            }
        }
        if (width <= 0 || height <= 0) throw new MediaException("Video stream missing");
        double duration = root.path("format").path("duration").asDouble(0);
        if (!Double.isFinite(duration) || duration < 0) throw new MediaException("Invalid video duration");
        return new MediaMetadata(width, height, duration, audio);
    }

    public void createThumbnail(Path input, Path output) throws IOException {
        String position = probe(input).durationSeconds() > 4 ? "3" : "0";
        runner.run(List.of(ffmpeg, "-hide_banner", "-nostdin", "-n", "-protocol_whitelist", "file,pipe", "-ss", position, "-i", input.toString(), "-map", "0:V:0", "-frames:v", "1", "-vf", "scale=320:-2", "-update", "1", output.toString()), timeout, output, maxOutputSize);
        requireOutput(output);
    }

    public void resize(Path input, Path output, int width, int height) throws IOException {
        resize(input, output, width, height, value -> { });
    }

    public void resize(Path input, Path output, int width, int height, IntConsumer progress) throws IOException {
        MediaMetadata source = probe(input);
        if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0 || width >= source.width() || height >= source.height()) throw new IllegalArgumentException("Invalid dimensions");
        runner.run(List.of(ffmpeg, "-hide_banner", "-nostdin", "-n", "-nostats", "-progress", "pipe:1", "-protocol_whitelist", "file,pipe", "-i", input.toString(), "-map", "0:V:0", "-map", "0:a:0?", "-vf", "scale=" + width + ":" + height + ",setsar=1", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-threads:v", Integer.toString(threads), "-c:a", "aac", "-movflags", "+faststart", output.toString()), timeout, output, maxOutputSize, line -> updateProgress(line, source.durationSeconds(), progress));
        requireOutput(output);
        MediaMetadata result = probe(output);
        if (result.width() != width || result.height() != height) throw new MediaException("Invalid output dimensions");
        JsonNode streams = inspect(output).path("streams");
        boolean video = false;
        for (JsonNode stream : streams) {
            String type = stream.path("codec_type").asText();
            if ("video".equals(type) && stream.path("disposition").path("attached_pic").asInt() == 0 && !video) {
                if (!"h264".equals(stream.path("codec_name").asText())) throw new MediaException("Invalid video codec");
                video = true;
            }
            if ("audio".equals(type) && !"aac".equals(stream.path("codec_name").asText())) throw new MediaException("Invalid audio codec");
        }
        if (!video) throw new MediaException("Video stream missing");
    }

    public void extractAudio(Path input, Path output) throws IOException {
        extractAudio(input, output, value -> { });
    }

    public void extractAudio(Path input, Path output, IntConsumer progress) throws IOException {
        MediaMetadata source = probe(input);
        if (!source.hasAudio()) throw new MediaException("Audio stream missing");
        runner.run(List.of(ffmpeg, "-hide_banner", "-nostdin", "-n", "-nostats", "-progress", "pipe:1", "-protocol_whitelist", "file,pipe", "-i", input.toString(), "-map", "0:a:0", "-vn", "-c:a", "libmp3lame", "-b:a", "192k", output.toString()), timeout, output, maxOutputSize, line -> updateProgress(line, source.durationSeconds(), progress));
        requireOutput(output);
        JsonNode result = inspect(output);
        boolean audio = false;
        for (JsonNode stream : result.path("streams")) {
            if ("audio".equals(stream.path("codec_type").asText()) && "mp3".equals(stream.path("codec_name").asText())) audio = true;
        }
        if (!audio || !"mp3".equals(result.path("format").path("format_name").asText())) throw new MediaException("Invalid audio output");
    }

    private JsonNode inspect(Path input) throws IOException {
        String json = runner.run(List.of(ffprobe, "-v", "error", "-protocol_whitelist", "file,pipe", "-show_format", "-show_streams", "-of", "json", input.toString()), timeout);
        JsonNode root = mapper.readTree(json);
        if (root == null || !root.isObject()) throw new MediaException("Invalid media metadata");
        return root;
    }

    private void updateProgress(String line, double duration, IntConsumer progress) {
        if (duration <= 0 || !line.startsWith("out_time_us=")) return;
        try {
            long micros = Long.parseLong(line.substring("out_time_us=".length()));
            progress.accept(10 + (int) (80 * Math.max(0, Math.min(1, micros / (duration * 1000000)) )));
        } catch (NumberFormatException e) {
            // ignore non-numeric ffmpeg progress
        }
    }

    private void requireOutput(Path output) throws IOException {
        if (!Files.isRegularFile(output) || Files.size(output) == 0) throw new MediaException("Media output missing");
    }
}
