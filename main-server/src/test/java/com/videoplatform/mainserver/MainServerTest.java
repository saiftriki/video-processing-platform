package com.videoplatform.mainserver;

import com.videoplatform.mainserver.config.MainConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MainServerTest {
    @TempDir Path directory;

    @Test
    void validatesConfigurationAndReleasesLockAfterFailedStartup() throws Exception {
        Path configFile = directory.resolve("main.properties");
        Files.writeString(configFile, "data.directory=" + directory.resolve("data") + "\nhttp.frontendDirectory=" + directory.resolve("missing") + "\n");
        MainConfig config = MainConfig.load(configFile);
        assertEquals(8080, config.integer("http.port"));
        try (MainServer first = new MainServer(config)) { assertThrows(IOException.class, first::start); }
        try (MainServer second = new MainServer(config)) { assertThrows(IOException.class, second::start); }
        Files.writeString(configFile, "http.port=70000\n");
        assertThrows(IllegalArgumentException.class, () -> MainConfig.load(configFile));
    }
}
