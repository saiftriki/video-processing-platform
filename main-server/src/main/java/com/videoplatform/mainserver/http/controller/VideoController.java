package com.videoplatform.mainserver.http.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.videoplatform.contracts.grpc.storage.FileInfo;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.model.ProcessingState;
import com.videoplatform.mainserver.db.model.ProcessingStatus;
import com.videoplatform.mainserver.db.model.Session;
import com.videoplatform.mainserver.db.model.Video;
import com.videoplatform.mainserver.http.HttpResponse;
import com.videoplatform.mainserver.processing.JobManager;
import com.videoplatform.mainserver.storage.StorageClient;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

public final class VideoController {
    private final DB db;
    private final JobManager jobs;
    private final StorageClient storage;
    private final ObjectMapper mapper;
    private final int bodyLimit;
    private final long maxSize;
    private final Semaphore transfers = new Semaphore(8);
    private final AtomicInteger nextId;

    public VideoController(DB db, JobManager jobs, StorageClient storage, ObjectMapper mapper, int bodyLimit, long maxSize) {
        this.db = db; this.jobs = jobs; this.storage = storage; this.mapper = mapper; this.bodyLimit = bodyLimit; this.maxSize = maxSize;
        this.nextId = new AtomicInteger(db.nextVideoId());
    }

    public void list(HttpExchange exchange, Session session) throws IOException {
        HttpResponse.json(exchange, mapper, 200, db.findVideosByUser(session.userId()).stream().sorted(java.util.Comparator.comparingInt(Video::id).reversed()).map(this::publicVideo).toList());
    }

    public void resize(HttpExchange exchange, Session session) throws IOException {
        JsonNode json = HttpResponse.readJson(exchange, mapper, bodyLimit);
        HttpResponse.fields(json, java.util.Set.of("videoId", "width", "height"));
        JsonNode id = json.get("videoId"), width = json.get("width"), height = json.get("height");
        if (id == null || !id.isTextual() || width == null || !width.isIntegralNumber() || !width.canConvertToInt()
                || height == null || !height.isIntegralNumber() || !height.canConvertToInt()) throw bad();
        Video video = owned(id.textValue(), session.userId());
        int w = width.intValue(), h = height.intValue();
        if (video.analysis().status() != ProcessingStatus.COMPLETED) throw new HttpResponse.RequestException(409, "ANALYSIS_NOT_READY");
        if (w <= 0 || h <= 0 || w % 2 != 0 || h % 2 != 0 || video.dimensions() == null
                || w >= video.dimensions().width() || h >= video.dimensions().height()) throw bad();
        queued(exchange, jobs.submitResize(session.userId(), video.videoId(), w, h));
    }

    public void audio(HttpExchange exchange, Session session) throws IOException {
        Map<String, String> query = query(exchange);
        if (query.size() != 1) throw bad();
        Video video = owned(query.get("videoId"), session.userId());
        if (video.analysis().status() != ProcessingStatus.COMPLETED) throw new HttpResponse.RequestException(409, "ANALYSIS_NOT_READY");
        if (!Boolean.TRUE.equals(video.hasAudio())) throw new HttpResponse.RequestException(400, "NO_AUDIO_TRACK");
        queued(exchange, jobs.submitAudioExtraction(session.userId(), video.videoId()));
    }

    public void upload(HttpExchange exchange, Session session) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.equalsIgnoreCase("application/octet-stream")) throw new HttpResponse.RequestException(415, "UNSUPPORTED_MEDIA_TYPE");
        String header = exchange.getRequestHeaders().getFirst("Filename");
        if (header == null) throw bad();
        String name;
        try { name = URLDecoder.decode(header.replace("+", "%2B"), StandardCharsets.UTF_8); } catch (IllegalArgumentException e) { throw bad(); }
        int dot = name.lastIndexOf('.');
        if (dot < 1 || name.contains("/") || name.contains("\\") || name.contains("..") || name.chars().anyMatch(Character::isISOControl)) throw bad();
        String extension = name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        if (!extension.equals("mp4") && !extension.equals("mov")) throw new HttpResponse.RequestException(415, "UNSUPPORTED_MEDIA_TYPE");
        OptionalLong size = OptionalLong.empty();
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null) {
            try { size = OptionalLong.of(Long.parseLong(length)); } catch (NumberFormatException e) { throw bad(); }
            if (size.getAsLong() <= 0) throw bad();
            if (size.getAsLong() > maxSize) throw new HttpResponse.RequestException(413, "FILE_TOO_LARGE");
        }
        if (!transfers.tryAcquire()) throw new HttpResponse.RequestException(503, "SERVICE_UNAVAILABLE");
        try {
            String videoId = UUID.randomUUID().toString(), jobId = UUID.randomUUID().toString();
            FileRef ref = FileRef.newBuilder().setVideoId(videoId).setFilename("original." + extension).build();
            java.io.InputStream input = new java.io.FilterInputStream(exchange.getRequestBody()) {
                private long count;
                @Override public int read() throws IOException {
                    int value = in.read();
                    if (value >= 0 && ++count > maxSize) throw new HttpResponse.RequestException(413, "FILE_TOO_LARGE");
                    return value;
                }
                @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                    int read = in.read(bytes, offset, length);
                    if (read > 0 && (count += read) > maxSize) throw new HttpResponse.RequestException(413, "FILE_TOO_LARGE");
                    return read;
                }
            };
            storage.upload(ref, input, size);
            ProcessingState analysis = new ProcessingState(ProcessingStatus.QUEUED, 0, jobId, null, null);
            ProcessingState audio = new ProcessingState(ProcessingStatus.NOT_REQUESTED, 0, null, null, null);
            Video video = new Video(nextId.getAndIncrement(), videoId, name.substring(0, dot), extension, session.userId(), null, null, null, analysis, audio, Map.of());
            jobs.submitVideoWithAnalysis(video);
            HttpResponse.json(exchange, mapper, 201, Map.of("status", "success", "message", "The file was uploaded successfully.", "videoId", videoId));
        } finally { transfers.release(); }
    }

    public void asset(HttpExchange exchange, Session session) throws IOException {
        Map<String, String> q = query(exchange);
        Video video = owned(q.get("videoId"), session.userId());
        String type = q.get("type"), dimensions = q.get("dimensions"), filename;
        if (type == null || q.size() != (dimensions == null ? 2 : 3)) throw bad();
        ProcessingState state;
        switch (type) {
            case "original" -> { if (dimensions != null) throw bad(); filename = "original." + video.extension(); state = video.analysis(); }
            case "thumbnail" -> { if (dimensions != null) throw bad(); filename = "thumbnail.jpg"; state = video.analysis(); }
            case "audio" -> { if (dimensions != null) throw bad(); filename = "audio.mp3"; state = video.extractedAudio(); }
            case "resize" -> {
                if (dimensions == null || !dimensions.matches("[1-9][0-9]*x[1-9][0-9]*")) throw bad();
                filename = dimensions + ".mp4"; state = video.resizes().get(dimensions);
            }
            default -> throw new HttpResponse.RequestException(404, "ASSET_NOT_FOUND");
        }
        if (state == null || state.status() != ProcessingStatus.COMPLETED) throw new HttpResponse.RequestException(409, "ASSET_NOT_READY");
        if (!transfers.tryAcquire()) throw new HttpResponse.RequestException(503, "SERVICE_UNAVAILABLE");
        try {
            FileRef ref = FileRef.newBuilder().setVideoId(video.videoId()).setFilename(filename).build();
            FileInfo info = storage.getFileInfo(ref);
            exchange.getResponseHeaders().set("Content-Type", info.getContentType());
            exchange.getResponseHeaders().set("Content-Disposition", (type.equals("thumbnail") ? "inline" : "attachment") + "; filename=\"" + filename + "\"");
            exchange.sendResponseHeaders(200, info.getSizeBytes());
            storage.download(ref, exchange.getResponseBody(), info.getSizeBytes());
        } finally { transfers.release(); }
    }

    private Video owned(String id, int user) throws HttpResponse.RequestException {
        try { if (id == null || !UUID.fromString(id).toString().equals(id)) throw bad(); }
        catch (IllegalArgumentException e) { throw bad(); }
        return db.findVideo(id).filter(video -> video.userId() == user).orElseThrow(() -> new HttpResponse.RequestException(404, "VIDEO_NOT_FOUND"));
    }

    private Map<String, String> query(HttpExchange exchange) throws HttpResponse.RequestException {
        Map<String, String> values = new HashMap<>();
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return values;
        try {
            for (String part : query.split("&", -1)) {
                String[] pair = part.split("=", 2);
                if (pair.length != 2 || values.putIfAbsent(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8)) != null) throw bad();
            }
        } catch (IllegalArgumentException e) { throw bad(); }
        return values;
    }

    private void queued(HttpExchange exchange, String id) throws IOException {
        HttpResponse.json(exchange, mapper, 202, Map.of("status", "success", "message", "The job has been queued.", "jobId", id));
    }
    private HttpResponse.RequestException bad() { return new HttpResponse.RequestException(400, "INVALID_REQUEST"); }
    private Map<String, Object> publicVideo(Video video) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", video.id()); result.put("videoId", video.videoId()); result.put("name", video.name()); result.put("extension", video.extension());
        result.put("userId", video.userId()); result.put("dimensions", video.dimensions()); result.put("durationSeconds", video.durationSeconds()); result.put("hasAudio", video.hasAudio());
        result.put("analysis", publicState(video.analysis())); result.put("extractedAudio", publicState(video.extractedAudio()));
        Map<String, Object> resizes = new HashMap<>(); video.resizes().forEach((key, value) -> resizes.put(key, publicState(value))); result.put("resizes", resizes);
        return result;
    }
    private Map<String, Object> publicState(ProcessingState state) {
        Map<String, Object> result = new LinkedHashMap<>(); result.put("status", state.status()); result.put("progress", state.progress());
        if (state.jobId() != null) result.put("jobId", state.jobId()); if (state.error() != null) result.put("error", state.error()); return result;
    }
}
