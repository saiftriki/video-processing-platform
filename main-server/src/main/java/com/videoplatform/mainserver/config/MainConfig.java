package com.videoplatform.mainserver.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

public final class MainConfig {
    private final Properties properties;

    private MainConfig(Properties properties) {
        this.properties = properties;
        for (String key : new String[]{"http.port", "job.control.port", "storage.port"}) {
            int port = integer(key);
            if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port: " + key);
        }
        for (String key : new String[]{"http.threadPoolSize", "http.requestQueueSize", "http.maxJsonBodyBytes", "http.sessionDurationHours", "job.control.threadPoolSize", "job.leaseSeconds", "job.recoveryIntervalSeconds", "data.saveIntervalSeconds", "security.passwordIterations", "shutdown.graceSeconds"}) {
            if (integer(key) < 1) throw new IllegalArgumentException("Invalid configuration: " + key);
        }
        storage();
        if (number("upload.maxFileSizeBytes") < 1 || number("upload.maxFileSizeBytes") > 2147483648L) throw new IllegalArgumentException("Invalid upload size");
    }

    public static MainConfig load(Path external) throws IOException {
        Properties values = new Properties();
        try (InputStream input = MainConfig.class.getResourceAsStream("/application.properties")) {
            if (input == null) throw new IOException("Main server defaults missing");
            values.load(input);
        }
        if (external != null) try (InputStream input = Files.newInputStream(external)) { values.load(input); }
        for (String key : values.stringPropertyNames()) {
            String value = System.getenv(key.replace('.', '_').toUpperCase(Locale.ROOT));
            if (value != null) values.setProperty(key, value);
        }
        return new MainConfig(values);
    }

    public String value(String key) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing configuration: " + key);
        return value;
    }
    public int integer(String key) { return Integer.parseInt(value(key)); }
    public String optional(String key) { return properties.getProperty(key); }
    public long number(String key) { return Long.parseLong(value(key)); }
    public boolean apiOnly() {
        String value = value("http.apiOnly");
        if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException("Invalid apiOnly setting");
        return Boolean.parseBoolean(value);
    }
    public StorageConfig storage() {
        return new StorageConfig(value("storage.host"), integer("storage.port"), number("storage.maxFileSizeBytes"),
                integer("storage.chunkSizeBytes"), integer("grpc.maxInboundMessageSize"), number("grpc.unaryTimeoutSeconds"), number("grpc.transferTimeoutSeconds"));
    }
}
