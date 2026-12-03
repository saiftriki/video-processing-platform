package com.videoplatform.mainserver.db;

import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.mainserver.db.model.Dimensions;
import com.videoplatform.mainserver.db.model.Job;
import com.videoplatform.mainserver.db.model.ProcessingState;
import com.videoplatform.mainserver.db.model.ProcessingStatus;
import com.videoplatform.mainserver.db.model.Session;
import com.videoplatform.mainserver.db.model.User;
import com.videoplatform.mainserver.db.model.Video;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class DB {
    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<Integer, User> users = new HashMap<>();
    private final Map<String, Video> videos = new HashMap<>();
    private final Map<String, Job> jobs = new HashMap<>();
    private final EnumSet<DataFile> dirtyFiles = EnumSet.noneOf(DataFile.class);
    private final JsonFileStore fileStore;

    public DB(Path directory) throws IOException {
        fileStore = new JsonFileStore(directory);
        if (!Files.exists(directory) || isEmpty(directory)) {
            initialize();
        }
        update();
    }

    private void initialize() throws IOException {
        String firstName = System.getenv("DEMO_USER1_USERNAME");
        String firstPassword = System.getenv("DEMO_USER1_PASSWORD");
        String secondName = System.getenv("DEMO_USER2_USERNAME");
        String secondPassword = System.getenv("DEMO_USER2_PASSWORD");
        if (blank(firstName) || blank(firstPassword) || blank(secondName) || blank(secondPassword) || firstName.equals(secondName))
            throw new IOException("Two distinct demonstration accounts are required");
        User first = new User(1, firstName, firstName, hashPassword(firstPassword));
        User second = new User(2, secondName, secondName, hashPassword(secondPassword));
        fileStore.save("users.json", List.of(first, second));
        fileStore.save("sessions.json", List.of());
        fileStore.save("videos.json", List.of());
        fileStore.save("jobs.json", List.of());
    }

    private String hashPassword(String password) throws IOException {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 600000, 256);
        try {
            byte[] hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return "pbkdf2-sha256$600000$" + Base64.getEncoder().encodeToString(salt) + "$" + Base64.getEncoder().encodeToString(hash);
        } catch (GeneralSecurityException e) {
            throw new IOException("Password hashing unavailable", e);
        } finally {
            spec.clearPassword();
        }
    }

    private boolean isEmpty(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            return entries.findAny().isEmpty();
        }
    }

    public synchronized void update() throws IOException {
        if (!dirtyFiles.isEmpty()) throw new IllegalStateException("Unsaved data");
        Map<String, Session> newSessions = new HashMap<>();
        Map<Integer, User> newUsers = new HashMap<>();
        Map<String, Video> newVideos = new HashMap<>();
        Map<String, Job> newJobs = new HashMap<>();
        Set<String> usernames = new HashSet<>();
        for (User user : fileStore.load("users.json", User.class)) {
            if (user == null || user.id() <= 0 || blank(user.username()) || blank(user.name()) || blank(user.passwordHash())
                    || newUsers.putIfAbsent(user.id(), user) != null || !usernames.add(user.username())) throw new IOException("Invalid users data");
        }
        for (Session session : fileStore.load("sessions.json", Session.class)) {
            if (session == null || blank(session.token()) || session.expiresAt() == null || !newUsers.containsKey(session.userId())
                    || newSessions.putIfAbsent(session.token(), session) != null) throw new IOException("Invalid sessions data");
        }
        Set<Integer> videoIds = new HashSet<>();
        for (Video video : fileStore.load("videos.json", Video.class)) {
            if (video == null || !uuid(video.videoId()) || video.id() <= 0 || !videoIds.add(video.id())
                    || !newUsers.containsKey(video.userId()) || blank(video.name()) || !("mp4".equals(video.extension()) || "mov".equals(video.extension()))
                    || !validState(video.analysis()) || !validState(video.extractedAudio()) || video.resizes() == null
                    || video.resizes().values().stream().anyMatch(state -> !validState(state))
                    || video.resizes().keySet().stream().anyMatch(key -> !validResizeKey(key))
                    || (video.dimensions() != null && (video.dimensions().width() <= 0 || video.dimensions().height() <= 0))
                    || (video.durationSeconds() != null && (!Double.isFinite(video.durationSeconds()) || video.durationSeconds() < 0))
                    || newVideos.putIfAbsent(video.videoId(), video) != null) throw new IOException("Invalid videos data");
        }
        for (Job job : fileStore.load("jobs.json", Job.class)) {
            if (job == null || !uuid(job.id()) || !newVideos.containsKey(job.videoId()) || job.type() == null || job.parameters() == null
                    || (job.status() != ProcessingStatus.QUEUED && job.status() != ProcessingStatus.PROCESSING) || job.createdAt() == null
                    || !validJob(job)
                    || newJobs.putIfAbsent(job.id(), job) != null) throw new IOException("Invalid jobs data");
        }
        sessions.clear(); sessions.putAll(newSessions);
        users.clear(); users.putAll(newUsers);
        videos.clear(); videos.putAll(newVideos);
        jobs.clear(); jobs.putAll(newJobs);
    }

    public synchronized void save() throws IOException {
        for (DataFile file : DataFile.values()) persist(file);
    }

    private void persist(DataFile file) throws IOException {
        if (!dirtyFiles.contains(file)) return;
        switch (file) {
            case SESSIONS -> fileStore.save("sessions.json", sessions.values());
            case USERS -> fileStore.save("users.json", users.values());
            case VIDEOS -> fileStore.save("videos.json", videos.values());
            case JOBS -> fileStore.save("jobs.json", jobs.values());
        }
        dirtyFiles.remove(file);
    }

    public synchronized Optional<Session> findSession(String token) {
        Session session = sessions.get(token);
        return session != null && session.expiresAt().isAfter(Instant.now()) ? Optional.of(session) : Optional.empty();
    }

    public synchronized void createSession(Session session) throws IOException {
        if (session == null || blank(session.token()) || session.expiresAt() == null || !session.expiresAt().isAfter(Instant.now())
                || !users.containsKey(session.userId()) || sessions.containsKey(session.token())) throw new IllegalArgumentException("Invalid session");
        sessions.put(session.token(), session); dirtyFiles.add(DataFile.SESSIONS); persist(DataFile.SESSIONS);
    }

    public synchronized void deleteSession(String token) throws IOException {
        if (sessions.remove(token) != null) dirtyFiles.add(DataFile.SESSIONS);
        persist(DataFile.SESSIONS);
    }

    public synchronized void removeExpiredSessions() throws IOException {
        if (sessions.values().removeIf(session -> !session.expiresAt().isAfter(Instant.now()))) dirtyFiles.add(DataFile.SESSIONS);
        persist(DataFile.SESSIONS);
    }

    public synchronized Optional<User> findUser(int id) { return Optional.ofNullable(users.get(id)); }
    public synchronized Optional<User> findUserByUsername(String username) {
        return users.values().stream().filter(user -> user.username().equals(username)).findFirst();
    }
    public synchronized void updateUser(User user) throws IOException {
        if (user == null || !users.containsKey(user.id()) || blank(user.name()) || blank(user.username()) || blank(user.passwordHash())
                || users.values().stream().anyMatch(other -> other.id() != user.id() && other.username().equals(user.username())))
            throw new IllegalArgumentException("Invalid user");
        users.put(user.id(), user); dirtyFiles.add(DataFile.USERS); persist(DataFile.USERS);
    }
    public synchronized Optional<Video> findVideo(String id) { return Optional.ofNullable(videos.get(id)); }
    public synchronized List<Video> findAllVideos() { return List.copyOf(videos.values()); }

    public synchronized Optional<ProcessingState> findFinalizedState(String jobId) {
        if (jobId == null) return Optional.empty();
        for (Video video : videos.values()) {
            List<ProcessingState> states = new java.util.ArrayList<>(video.resizes().values());
            states.add(video.analysis());
            states.add(video.extractedAudio());
            for (ProcessingState current : states) {
                if (jobId.equals(current.jobId()) && (current.status() == ProcessingStatus.COMPLETED
                        || current.status() == ProcessingStatus.FAILED)) return Optional.of(current);
            }
        }
        return Optional.empty();
    }
    public synchronized List<Video> findVideosByUser(int userId) {
        return videos.values().stream().filter(video -> video.userId() == userId).toList();
    }
    public synchronized int nextVideoId() {
        return Math.addExact(videos.values().stream().mapToInt(Video::id).max().orElse(0), 1);
    }
    public synchronized void createVideo(Video video) throws IOException {
        if (video == null || !uuid(video.videoId()) || video.id() <= 0 || !users.containsKey(video.userId())
                || videos.containsKey(video.videoId()) || videos.values().stream().anyMatch(v -> v.id() == video.id())
                || blank(video.name()) || !("mp4".equals(video.extension()) || "mov".equals(video.extension()))
                || !validState(video.analysis()) || !validState(video.extractedAudio())
                || video.resizes().keySet().stream().anyMatch(key -> !validResizeKey(key))
                || video.resizes().values().stream().anyMatch(value -> !validState(value))) throw new IllegalArgumentException("Invalid video");
        videos.put(video.videoId(), video); dirtyFiles.add(DataFile.VIDEOS); persist(DataFile.VIDEOS);
    }
    public synchronized void createVideoWithAnalysisJob(Video video, Job job) throws IOException {
        if (video == null || job == null || job.type() != JobType.ANALYZE_VIDEO || !video.videoId().equals(job.videoId())
                || !uuid(job.id()) || job.status() != ProcessingStatus.QUEUED || job.createdAt() == null || job.published()
                || job.parameters() == null || job.parameters().width() != null || job.parameters().height() != null
                || video.analysis() == null || video.analysis().status() != ProcessingStatus.QUEUED
                || !job.id().equals(video.analysis().jobId()) || jobs.containsKey(job.id()))
            throw new IllegalArgumentException("Invalid analysis job");
        createVideo(video);
        jobs.put(job.id(), job); dirtyFiles.add(DataFile.JOBS); persist(DataFile.JOBS);
    }
    public synchronized Optional<Job> findJob(String id) { return Optional.ofNullable(jobs.get(id)); }
    public synchronized List<Job> findActiveJobs() { return List.copyOf(jobs.values()); }

    public synchronized void createJob(Job job) throws IOException {
        if (dirtyFiles.contains(DataFile.JOBS) || dirtyFiles.contains(DataFile.VIDEOS)) save();
        Video video = job == null ? null : videos.get(job.videoId());
        if (video == null || !uuid(job.id()) || jobs.containsKey(job.id()) || job.type() == null || job.parameters() == null
                || job.status() != ProcessingStatus.QUEUED || job.createdAt() == null || job.published() || !validJob(job)) throw new IllegalArgumentException("Invalid job");
        if (jobs.values().stream().anyMatch(active -> active.videoId().equals(job.videoId()) && active.type() == job.type()
                && (job.type() != JobType.RESIZE || active.parameters().equals(job.parameters()))))
            throw new IllegalStateException("Treatment already requested");
        ProcessingState previous = state(video, job);
        if (previous != null && previous.status() != ProcessingStatus.NOT_REQUESTED && previous.status() != ProcessingStatus.FAILED)
            throw new IllegalStateException("Treatment already requested");
        if (job.type() == JobType.RESIZE) {
            Integer w = job.parameters().width(), h = job.parameters().height();
            if (video.analysis().status() != ProcessingStatus.COMPLETED || video.dimensions() == null || w == null || h == null
                    || w <= 0 || h <= 0 || w % 2 != 0 || h % 2 != 0 || w >= video.dimensions().width() || h >= video.dimensions().height())
                throw new IllegalArgumentException("Invalid dimensions");
        } else if (job.parameters().width() != null || job.parameters().height() != null) throw new IllegalArgumentException("Invalid parameters");
        if (job.type() == JobType.EXTRACT_AUDIO && (video.analysis().status() != ProcessingStatus.COMPLETED || !Boolean.TRUE.equals(video.hasAudio())))
            throw new IllegalStateException("Audio unavailable");
        jobs.put(job.id(), job); dirtyFiles.add(DataFile.JOBS);
        persist(DataFile.JOBS);
        videos.put(video.videoId(), withState(video, job, new ProcessingState(ProcessingStatus.QUEUED, 0, job.id(), null, null)));
        dirtyFiles.add(DataFile.VIDEOS); persist(DataFile.VIDEOS);
    }

    public synchronized void markJobPublished(String id) throws IOException {
        Job job = jobs.get(id);
        if (job != null && !job.published()) {
            jobs.put(id, new Job(job.id(), job.videoId(), job.type(), job.parameters(), job.status(), true, job.workerId(), job.attemptId(), job.deliveryCount(), job.leaseExpiresAt(), job.createdAt()));
            dirtyFiles.add(DataFile.JOBS);
        }
        persist(DataFile.JOBS);
    }

    public synchronized Job startJob(String id, String workerId, int deliveryCount, String attemptId, Instant leaseExpiresAt) throws IOException {
        Job job = jobs.get(id);
        Instant now = Instant.now();
        if (job == null || blank(workerId) || deliveryCount < 1 || !uuid(attemptId) || leaseExpiresAt == null || !leaseExpiresAt.isAfter(now))
            throw new IllegalArgumentException("Invalid attempt");
        if (job.leaseExpiresAt() != null && job.leaseExpiresAt().isAfter(now)) {
            if (workerId.equals(job.workerId()) && deliveryCount == job.deliveryCount()) {
                persist(DataFile.JOBS);
                Video existingVideo = videos.get(job.videoId());
                ProcessingState existingState = state(existingVideo, job);
                if (existingState == null || !id.equals(existingState.jobId())
                        || (existingState.status() != ProcessingStatus.QUEUED
                        && existingState.status() != ProcessingStatus.PROCESSING)) {
                    throw new IllegalStateException("Job is no longer active");
                }
                if (existingState != null && id.equals(existingState.jobId())
                        && (existingState.status() == ProcessingStatus.QUEUED
                        || (existingState.status() == ProcessingStatus.PROCESSING
                        && !job.attemptId().equals(existingState.attemptId())))) {
                    videos.put(existingVideo.videoId(), withState(existingVideo, job,
                            new ProcessingState(ProcessingStatus.PROCESSING, 0, id, job.attemptId(), null)));
                    dirtyFiles.add(DataFile.VIDEOS);
                }
                persist(DataFile.VIDEOS); return job;
            }
            throw new IllegalStateException("Job is busy");
        }
        Video video = videos.get(job.videoId());
        ProcessingState current = state(video, job);
        if (current == null || !id.equals(current.jobId()) || (current.status() != ProcessingStatus.QUEUED && current.status() != ProcessingStatus.PROCESSING))
            throw new IllegalStateException("Job is no longer active");
        Job started = new Job(job.id(), job.videoId(), job.type(), job.parameters(), ProcessingStatus.PROCESSING,
                job.published(), workerId, attemptId, deliveryCount, leaseExpiresAt, job.createdAt());
        jobs.put(id, started);
        dirtyFiles.add(DataFile.JOBS); persist(DataFile.JOBS);
        videos.put(video.videoId(), withState(video, job, new ProcessingState(ProcessingStatus.PROCESSING, 0, id, attemptId, null)));
        dirtyFiles.add(DataFile.VIDEOS); persist(DataFile.VIDEOS);
        return started;
    }

    public synchronized void updateProgress(String id, String workerId, String attemptId, int progress, Instant leaseExpiresAt) {
        Job job = authorized(id, workerId, attemptId);
        if (progress < 0 || progress > 99 || leaseExpiresAt == null || !leaseExpiresAt.isAfter(Instant.now()))
            throw new IllegalArgumentException("Invalid progress");
        Video video = videos.get(job.videoId());
        ProcessingState current = state(video, job);
        videos.put(video.videoId(), withState(video, job, new ProcessingState(ProcessingStatus.PROCESSING,
                Math.max(current.progress(), progress), id, attemptId, null)));
        jobs.put(id, new Job(job.id(), job.videoId(), job.type(), job.parameters(), job.status(), job.published(),
                workerId, attemptId, job.deliveryCount(), leaseExpiresAt, job.createdAt()));
        dirtyFiles.add(DataFile.JOBS); dirtyFiles.add(DataFile.VIDEOS);
    }

    public synchronized void completeJob(String id, String workerId, String attemptId, Dimensions dimensions,
                                         Double durationSeconds, Boolean hasAudio) throws IOException {
        finish(id, workerId, attemptId, ProcessingStatus.COMPLETED, null, dimensions, durationSeconds, hasAudio);
    }

    public synchronized void failJob(String id, String workerId, String attemptId, String error) throws IOException {
        if (blank(error)) throw new IllegalArgumentException("Invalid error");
        finish(id, workerId, attemptId, ProcessingStatus.FAILED, error, null, null, null);
    }

    public synchronized void failExhaustedJob(String id, String error) throws IOException {
        if (blank(error)) throw new IllegalArgumentException("Invalid error");
        Job job = jobs.get(id);
        if (job == null) { persist(DataFile.JOBS); return; }
        if (job.leaseExpiresAt() != null && job.leaseExpiresAt().isAfter(Instant.now()))
            throw new IllegalStateException("Job is busy");
        Video video = videos.get(job.videoId());
        ProcessingState current = state(video, job);
        if (current != null && id.equals(current.jobId()) && current.status() == ProcessingStatus.FAILED) {
            persist(DataFile.VIDEOS);
        } else if (current != null && id.equals(current.jobId())
                && (current.status() == ProcessingStatus.QUEUED || current.status() == ProcessingStatus.PROCESSING)) {
            videos.put(video.videoId(), withState(video, job, new ProcessingState(ProcessingStatus.FAILED,
                    current.progress(), id, current.attemptId(), error)));
            dirtyFiles.add(DataFile.VIDEOS); persist(DataFile.VIDEOS);
        }
        jobs.remove(id); dirtyFiles.add(DataFile.JOBS); persist(DataFile.JOBS);
    }

    public synchronized void removeFinalizedJob(String id) throws IOException {
        Job job = jobs.get(id);
        if (job == null) { persist(DataFile.JOBS); return; }
        ProcessingState current = state(videos.get(job.videoId()), job);
        if (current == null || !id.equals(current.jobId()) || (current.status() != ProcessingStatus.COMPLETED
                && current.status() != ProcessingStatus.FAILED)) throw new IllegalStateException("Job is not finalized");
        persist(DataFile.VIDEOS);
        jobs.remove(id); dirtyFiles.add(DataFile.JOBS); persist(DataFile.JOBS);
    }

    public synchronized void restoreQueuedState(String id) throws IOException {
        Job job = jobs.get(id);
        if (job == null || job.status() != ProcessingStatus.QUEUED) throw new IllegalStateException("Job is not queued");
        Video video = videos.get(job.videoId());
        ProcessingState current = state(video, job);
        if (current != null && id.equals(current.jobId()) && current.status() == ProcessingStatus.QUEUED) {
            persist(DataFile.VIDEOS);
            return;
        }
        if (current != null && current.status() != ProcessingStatus.NOT_REQUESTED && current.status() != ProcessingStatus.FAILED)
            throw new IllegalStateException("Treatment was replaced");
        if (current != null && current.jobId() != null && !id.equals(current.jobId()))
            throw new IllegalStateException("Treatment was replaced");
        videos.put(video.videoId(), withState(video, job, new ProcessingState(ProcessingStatus.QUEUED, 0, id, null, null)));
        dirtyFiles.add(DataFile.VIDEOS); persist(DataFile.VIDEOS);
    }

    public synchronized void restoreAnalysisJob(String videoId, Instant createdAt) throws IOException {
        Video video = videos.get(videoId);
        if (video == null || createdAt == null || video.analysis().status() != ProcessingStatus.QUEUED
                || !uuid(video.analysis().jobId())) throw new IllegalStateException("Analysis cannot be restored");
        String id = video.analysis().jobId();
        Job existing = jobs.get(id);
        if (existing != null) {
            if (!existing.videoId().equals(videoId) || existing.type() != JobType.ANALYZE_VIDEO)
                throw new IllegalStateException("Job identifier already used");
            persist(DataFile.JOBS);
            return;
        }
        jobs.put(id, new Job(id, videoId, JobType.ANALYZE_VIDEO, new JobParameters(null, null),
                ProcessingStatus.QUEUED, false, null, null, 0, null, createdAt));
        dirtyFiles.add(DataFile.JOBS); persist(DataFile.JOBS);
    }

    public synchronized void failMissingJob(String videoId, JobType type, JobParameters parameters,
                                            String expectedJobId, String error) throws IOException {
        Video video = videos.get(videoId);
        if (video == null || type == null || parameters == null || !uuid(expectedJobId) || blank(error)) {
            throw new IllegalArgumentException("Invalid missing job");
        }
        if (jobs.containsKey(expectedJobId)) throw new IllegalStateException("Job exists");
        Job reference = new Job(expectedJobId, videoId, type, parameters, ProcessingStatus.QUEUED,
                false, null, null, 0, null, Instant.now());
        if (!validJob(reference)) throw new IllegalArgumentException("Invalid parameters");
        ProcessingState current = state(video, reference);
        if (current != null && expectedJobId.equals(current.jobId()) && current.status() == ProcessingStatus.FAILED
                && error.equals(current.error())) {
            persist(DataFile.VIDEOS);
            return;
        }
        if (current == null || !expectedJobId.equals(current.jobId())
                || (current.status() != ProcessingStatus.QUEUED && current.status() != ProcessingStatus.PROCESSING)) {
            throw new IllegalStateException("Treatment was replaced");
        }
        videos.put(videoId, withState(video, reference, new ProcessingState(ProcessingStatus.FAILED,
                current.progress(), expectedJobId, current.attemptId(), error)));
        dirtyFiles.add(DataFile.VIDEOS);
        persist(DataFile.VIDEOS);
    }

    private void finish(String id, String workerId, String attemptId, ProcessingStatus status, String error,
                        Dimensions dimensions, Double durationSeconds, Boolean hasAudio) throws IOException {
        Job job = jobs.get(id);
        if (job == null) {
            for (Video video : videos.values()) {
                List<ProcessingState> states = new java.util.ArrayList<>(video.resizes().values());
                states.add(video.analysis()); states.add(video.extractedAudio());
                for (ProcessingState current : states) {
                    if (id.equals(current.jobId()) && attemptId.equals(current.attemptId()) && status == current.status()) {
                        persist(DataFile.VIDEOS); persist(DataFile.JOBS); return;
                    }
                }
            }
            throw new IllegalStateException("Job not found");
        }
        Video video = videos.get(job.videoId());
        ProcessingState current = state(video, job);
        if (current != null && id.equals(current.jobId()) && attemptId.equals(current.attemptId()) && current.status() == status
                && workerId != null && workerId.equals(job.workerId()) && attemptId.equals(job.attemptId())) {
            persist(DataFile.VIDEOS);
            jobs.remove(id); dirtyFiles.add(DataFile.JOBS); persist(DataFile.JOBS); return;
        }
        authorized(id, workerId, attemptId);
        if (status == ProcessingStatus.COMPLETED && job.type() == JobType.ANALYZE_VIDEO) {
            if (dimensions == null || dimensions.width() <= 0 || dimensions.height() <= 0 || durationSeconds == null
                    || !Double.isFinite(durationSeconds) || durationSeconds < 0 || hasAudio == null)
                throw new IllegalArgumentException("Invalid analysis");
            video = new Video(video.id(), video.videoId(), video.name(), video.extension(), video.userId(), dimensions,
                    durationSeconds, hasAudio, video.analysis(), video.extractedAudio(), video.resizes());
        }
        ProcessingState result = new ProcessingState(status, status == ProcessingStatus.COMPLETED ? 100 : current.progress(), id, attemptId, error);
        videos.put(video.videoId(), withState(video, job, result)); dirtyFiles.add(DataFile.VIDEOS);
        persist(DataFile.VIDEOS);
        jobs.remove(id); dirtyFiles.add(DataFile.JOBS); persist(DataFile.JOBS);
    }

    private Job authorized(String id, String workerId, String attemptId) {
        Job job = jobs.get(id);
        if (job == null || job.status() != ProcessingStatus.PROCESSING || workerId == null || !workerId.equals(job.workerId())
                || attemptId == null || !attemptId.equals(job.attemptId()) || job.leaseExpiresAt() == null
                || !job.leaseExpiresAt().isAfter(Instant.now())) throw new IllegalStateException("Attempt expired");
        ProcessingState current = state(videos.get(job.videoId()), job);
        if (current == null || current.status() != ProcessingStatus.PROCESSING || !id.equals(current.jobId())
                || !attemptId.equals(current.attemptId())) throw new IllegalStateException("Attempt replaced");
        return job;
    }

    private ProcessingState state(Video video, Job job) {
        return switch (job.type()) {
            case ANALYZE_VIDEO -> video.analysis();
            case EXTRACT_AUDIO -> video.extractedAudio();
            case RESIZE -> video.resizes().get(job.parameters().width() + "x" + job.parameters().height());
        };
    }
    private Video withState(Video video, Job job, ProcessingState state) {
        ProcessingState analysis = video.analysis(), audio = video.extractedAudio();
        Map<String, ProcessingState> resizes = new HashMap<>(video.resizes());
        switch (job.type()) {
            case ANALYZE_VIDEO -> analysis = state;
            case EXTRACT_AUDIO -> audio = state;
            case RESIZE -> resizes.put(job.parameters().width() + "x" + job.parameters().height(), state);
        }
        return new Video(video.id(), video.videoId(), video.name(), video.extension(), video.userId(), video.dimensions(), video.durationSeconds(), video.hasAudio(), analysis, audio, resizes);
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static boolean uuid(String value) {
        try { return value != null && UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException e) { return false; }
    }
    private static boolean validState(ProcessingState state) {
        return state != null && state.status() != null && state.progress() >= 0 && state.progress() <= 100
                && ((state.status() == ProcessingStatus.COMPLETED) == (state.progress() == 100))
                && (state.jobId() == null || uuid(state.jobId())) && (state.attemptId() == null || uuid(state.attemptId()));
    }

    private static boolean validResizeKey(String key) {
        if (key == null || !key.matches("[1-9][0-9]*x[1-9][0-9]*")) return false;
        try {
            String[] parts = key.split("x");
            return Integer.parseInt(parts[0]) % 2 == 0 && Integer.parseInt(parts[1]) % 2 == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean validJob(Job job) {
        if (job.deliveryCount() < 0) return false;
        if (job.type() == JobType.RESIZE) {
            Integer width = job.parameters().width();
            Integer height = job.parameters().height();
            if (width == null || height == null || width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) return false;
        } else if (job.parameters().width() != null || job.parameters().height() != null) return false;
        if (job.status() == ProcessingStatus.QUEUED)
            return job.workerId() == null && job.attemptId() == null && job.leaseExpiresAt() == null;
        return !blank(job.workerId()) && uuid(job.attemptId()) && job.deliveryCount() > 0 && job.leaseExpiresAt() != null;
    }
}
