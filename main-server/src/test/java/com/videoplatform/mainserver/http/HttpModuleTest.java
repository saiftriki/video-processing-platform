package com.videoplatform.mainserver.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoplatform.mainserver.config.StorageConfig;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.JsonFileStore;
import com.videoplatform.mainserver.db.model.User;
import com.videoplatform.mainserver.http.auth.PasswordHasher;
import com.videoplatform.mainserver.processing.JobManager;
import com.videoplatform.mainserver.processing.jms.JobPublisher;
import com.videoplatform.mainserver.storage.StorageClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpModuleTest {
    @TempDir Path directory;

    @Test
    void servesLoginSessionRoutesAndStaticAssets() throws Exception {
        Path data = directory.resolve("data");
        Files.createDirectories(data);
        JsonFileStore store = new JsonFileStore(data);
        store.save("users.json", List.of(new User(1, "Example", "example", new PasswordHasher(1000).hash("password".toCharArray()))));
        store.save("sessions.json", List.of()); store.save("videos.json", List.of()); store.save("jobs.json", List.of());
        DB db = new DB(data);
        Path frontend = Files.createDirectory(directory.resolve("dist"));
        Files.writeString(frontend.resolve("index.html"), "frontend");
        try (var factory = new ActiveMQConnectionFactory("tcp://127.0.0.1:1");
             var publisher = new JobPublisher(factory, null, null, "video.jobs");
             var storage = new StorageClient(new StorageConfig("localhost", 1, 2147483648L, 65536, 1048576, 1, 1));
             var module = new HttpModule("127.0.0.1", 0, 4, 8, 65536, frontend, Duration.ofHours(24), Set.of("http://localhost:5173"),
                     2147483648L, 1000, db, new JobManager(db, publisher, storage, 30), storage, new ObjectMapper())) {
            module.start();
            String base = "http://127.0.0.1:" + module.port();
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> unauthorized = client.send(HttpRequest.newBuilder(URI.create(base + "/api/user")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauthorized.statusCode());
            HttpResponse<String> login = client.send(HttpRequest.newBuilder(URI.create(base + "/api/login")).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"example\",\"password\":\"password\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, login.statusCode());
            String cookie = login.headers().firstValue("set-cookie").orElseThrow();
            assertTrue(cookie.contains("HttpOnly"));
            HttpResponse<String> user = client.send(HttpRequest.newBuilder(URI.create(base + "/api/user")).header("Cookie", cookie.split(";", 2)[0]).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, user.statusCode()); assertFalse(user.body().contains("passwordHash"));
            assertEquals(404, client.send(HttpRequest.newBuilder(URI.create(base + "/api/missing")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(405, client.send(HttpRequest.newBuilder(URI.create(base + "/api/login")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(403, client.send(HttpRequest.newBuilder(URI.create(base + "/api/login")).header("Origin", "http://untrusted.example")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(400, client.send(HttpRequest.newBuilder(URI.create(base + "/api/video/resize")).header("Cookie", cookie.split(";", 2)[0])
                    .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString("{\"videoId\":\"bad\",\"width\":4,\"height\":4}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals("frontend", client.send(HttpRequest.newBuilder(URI.create(base + "/videos")).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assertEquals(404, client.send(HttpRequest.newBuilder(URI.create(base + "/missing.js")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(204, client.send(HttpRequest.newBuilder(URI.create(base + "/api/logout")).header("Cookie", cookie.split(";", 2)[0]).DELETE().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/api/user")).header("Cookie", cookie.split(";", 2)[0]).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }
}
