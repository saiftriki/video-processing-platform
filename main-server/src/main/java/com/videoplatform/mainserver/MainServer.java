package com.videoplatform.mainserver;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.mainserver.config.MainConfig;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.http.HttpModule;
import com.videoplatform.mainserver.processing.JobManager;
import com.videoplatform.mainserver.processing.JobRecovery;
import com.videoplatform.mainserver.processing.grpc.JobControlServiceImpl;
import com.videoplatform.mainserver.processing.jms.DeadLetterConsumer;
import com.videoplatform.mainserver.processing.jms.JobPublisher;
import com.videoplatform.mainserver.storage.StorageClient;
import com.videoplatform.mainserver.storage.StorageException;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;

public final class MainServer implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(MainServer.class.getName());
    private final MainConfig config;
    private final CountDownLatch terminated = new CountDownLatch(1);
    private DB db;
    private FileChannel lockChannel;
    private FileLock lock;
    private StorageClient storage;
    private ActiveMQConnectionFactory factory;
    private JobPublisher publisher;
    private DeadLetterConsumer deadLetters;
    private JobRecovery recovery;
    private Server grpc;
    private ExecutorService grpcExecutor;
    private ScheduledExecutorService scheduler;
    private HttpModule http;
    private boolean closed;

    public MainServer(MainConfig config) { this.config = config; }

    public void start() throws Exception {
        try {
            Path data = Path.of(config.value("data.directory")).toAbsolutePath().normalize();
            Path parent = data.getParent();
            Files.createDirectories(parent);
            lockChannel = FileChannel.open(parent.resolve("." + data.getFileName() + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = lockChannel.tryLock();
            if (lock == null) throw new IOException("Data directory is already in use");
            if (!config.apiOnly() && !Files.isRegularFile(Path.of(config.value("http.frontendDirectory"), "index.html"))) throw new IOException("Frontend build is missing");
            db = new DB(data);
            storage = new StorageClient(config.storage());
            try {
                storage.getFileInfo(FileRef.newBuilder().setVideoId(UUID.randomUUID().toString()).setFilename("original.mp4").build());
            } catch (StorageException e) { if (e.code() != Status.Code.NOT_FOUND) throw e; }
            String username = config.optional("jms.username"), password = config.optional("jms.password");
            if (username == null || username.isBlank() || password == null || password.isBlank()) throw new IOException("Broker credentials are required");
            factory = new ActiveMQConnectionFactory(config.value("jms.broker.url"));
            try (var connection = factory.createConnection(username, password)) { connection.start(); }
            publisher = new JobPublisher(factory, username, password, config.value("jms.queue.name"));
            JobManager manager = new JobManager(db, publisher, storage, config.integer("job.leaseSeconds"));
            recovery = new JobRecovery(db, manager, storage, config.integer("job.leaseSeconds"), config.number("job.recoveryIntervalSeconds"));
            recovery.recover();
            for (var job : db.findActiveJobs()) {
                var video = db.findVideo(job.videoId()).orElseThrow(() -> new IOException("Job video missing"));
                var state = switch (job.type()) {
                    case ANALYZE_VIDEO -> video.analysis();
                    case EXTRACT_AUDIO -> video.extractedAudio();
                    case RESIZE -> video.resizes().get(job.parameters().width() + "x" + job.parameters().height());
                };
                if (state == null || !job.id().equals(state.jobId()) || state.status() != job.status()) {
                    throw new IOException("Job recovery is inconsistent");
                }
            }
            grpcExecutor = Executors.newFixedThreadPool(config.integer("job.control.threadPoolSize"));
            grpc = NettyServerBuilder.forAddress(new InetSocketAddress(config.value("job.control.bindHost"), config.integer("job.control.port")))
                    .executor(grpcExecutor).maxInboundMessageSize(config.integer("grpc.maxInboundMessageSize"))
                    .addService(new JobControlServiceImpl(manager)).build().start();
            deadLetters = new DeadLetterConsumer(factory, username, password, config.value("jms.dlq.name"), manager, config.number("jms.redeliveryDelayMillis"));
            deadLetters.start();
            recovery.start();
            scheduler = Executors.newSingleThreadScheduledExecutor();
            scheduler.scheduleWithFixedDelay(() -> {
                try { db.save(); db.removeExpiredSessions(); } catch (IOException | RuntimeException e) { LOGGER.warning("Periodic persistence failed"); }
            }, config.number("data.saveIntervalSeconds"), config.number("data.saveIntervalSeconds"), TimeUnit.SECONDS);
            Set<String> origins = Set.copyOf(Arrays.asList(config.value("http.allowedOrigins").split(",")));
            http = new HttpModule(config.value("http.host"), config.integer("http.port"), config.integer("http.threadPoolSize"), config.integer("http.requestQueueSize"),
                    config.integer("http.maxJsonBodyBytes"), Path.of(config.value("http.frontendDirectory")), Duration.ofHours(config.number("http.sessionDurationHours")), origins,
                    config.number("upload.maxFileSizeBytes"), config.integer("security.passwordIterations"), db, manager, storage, new ObjectMapper());
            http.start();
        } catch (Exception e) { close(); throw e; }
    }

    public void awaitTermination() throws InterruptedException { terminated.await(); }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (http != null) http.close();
        if (recovery != null) recovery.close();
        if (deadLetters != null) try { deadLetters.close(); } catch (Exception e) { LOGGER.warning("Dead letter shutdown failed"); }
        if (grpc != null) {
            grpc.shutdown();
            try { if (!grpc.awaitTermination(config.number("shutdown.graceSeconds"), TimeUnit.SECONDS)) grpc.shutdownNow(); }
            catch (InterruptedException e) { grpc.shutdownNow(); Thread.currentThread().interrupt(); }
        }
        if (grpcExecutor != null) grpcExecutor.shutdownNow();
        if (scheduler != null) {
            scheduler.shutdownNow();
            try { scheduler.awaitTermination(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (db != null) try { db.save(); } catch (IOException e) { LOGGER.warning("Final persistence failed"); }
        if (publisher != null) try { publisher.close(); } catch (Exception e) { LOGGER.warning("Publisher shutdown failed"); }
        if (factory != null) factory.close();
        if (storage != null) storage.close();
        try { if (lock != null) lock.release(); if (lockChannel != null) lockChannel.close(); } catch (IOException e) { LOGGER.warning("Data lock release failed"); }
        terminated.countDown();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0 && (args.length != 2 || !args[0].equals("--config"))) throw new IllegalArgumentException("Expected --config <path>");
        MainServer server = new MainServer(MainConfig.load(args.length == 0 ? null : Path.of(args[1])));
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "main-server-shutdown"));
        server.start();
        server.awaitTermination();
    }
}
