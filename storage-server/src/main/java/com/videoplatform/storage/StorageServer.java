package com.videoplatform.storage;

import com.videoplatform.storage.config.StorageConfig;
import com.videoplatform.storage.files.FileStorage;
import com.videoplatform.storage.grpc.StorageServiceImpl;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class StorageServer {
    private final StorageConfig config;
    private final ExecutorService executor;
    private final Server server;

    public StorageServer(StorageConfig config) throws IOException {
        this.config = config;
        executor = new ThreadPoolExecutor(config.threadPoolSize(), config.threadPoolSize(), 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(32, config.maxConcurrentTransfers() * 4)), new ThreadPoolExecutor.AbortPolicy());
        FileStorage storage = new FileStorage(config.storageDirectory(), config.maxFileSizeBytes(), config.chunkSizeBytes());
        server = NettyServerBuilder.forAddress(new InetSocketAddress(config.bindHost(), config.port()))
                .maxInboundMessageSize(config.maxInboundMessageSize()).executor(executor)
                .addService(new StorageServiceImpl(storage, config.maxConcurrentTransfers(), config.chunkSizeBytes(), executor)).build();
    }

    public void start() throws IOException { server.start(); }
    public void awaitTermination() throws InterruptedException { server.awaitTermination(); }
    public void stop() throws InterruptedException {
        server.shutdown();
        if (!server.awaitTermination(10, TimeUnit.SECONDS)) { server.shutdownNow(); server.awaitTermination(10, TimeUnit.SECONDS); }
        executor.shutdown();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) executor.shutdownNow();
    }

    public static void main(String[] args) throws Exception {
        Properties properties = new Properties();
        try (InputStream input = StorageServer.class.getResourceAsStream("/application.properties")) { properties.load(input); }
        if (args.length != 0) {
            if (args.length != 2 || !"--config".equals(args[0])) throw new IllegalArgumentException("Expected --config <path>");
            try (InputStream input = Files.newInputStream(Path.of(args[1]))) { properties.load(input); }
        }
        for (String key : properties.stringPropertyNames()) {
            String value = System.getenv(key.replace('.', '_').toUpperCase(java.util.Locale.ROOT));
            if (value != null) properties.setProperty(key, value);
        }
        StorageConfig config = new StorageConfig(properties.getProperty("storage.bindHost"), Integer.parseInt(properties.getProperty("storage.port")),
                Path.of(properties.getProperty("storage.directory")), Long.parseLong(properties.getProperty("storage.maxFileSizeBytes")),
                Integer.parseInt(properties.getProperty("storage.chunkSizeBytes")), Integer.parseInt(properties.getProperty("storage.threadPoolSize")),
                Integer.parseInt(properties.getProperty("storage.maxConcurrentTransfers")), Integer.parseInt(properties.getProperty("grpc.maxInboundMessageSize")));
        StorageServer application = new StorageServer(config);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { application.stop(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        application.start();
        application.awaitTermination();
    }
}
