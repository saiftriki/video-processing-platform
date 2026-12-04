package com.videoplatform.mainserver.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.model.Session;
import com.videoplatform.mainserver.http.auth.PasswordHasher;
import com.videoplatform.mainserver.http.auth.SessionAuth;
import com.videoplatform.mainserver.http.controller.UserController;
import com.videoplatform.mainserver.http.controller.VideoController;
import com.videoplatform.mainserver.processing.JobManager;
import com.videoplatform.mainserver.storage.StorageClient;
import com.videoplatform.mainserver.storage.StorageException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public final class HttpModule implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(HttpModule.class.getName());
    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final ObjectMapper mapper;
    private final SessionAuth auth;

    public HttpModule(String host, int port, int threads, int queueSize, int bodyLimit, Path frontend,
                      Duration sessionDuration, Set<String> origins, long maxUpload, int passwordIterations,
                      DB db, JobManager jobs, StorageClient storage, ObjectMapper mapper) throws IOException {
        this.mapper = mapper;
        this.auth = new SessionAuth(db, sessionDuration);
        UserController users = new UserController(db, auth, new PasswordHasher(passwordIterations), mapper, bodyLimit);
        VideoController videos = new VideoController(db, jobs, storage, mapper, bodyLimit, maxUpload);
        Router router = new Router(mapper, origins);
        router.add("POST", "/api/login", wrap(false, (exchange, session) -> users.login(exchange)));
        router.add("DELETE", "/api/logout", wrap(true, (exchange, session) -> users.logout(exchange)));
        router.add("GET", "/api/user", wrap(true, users::get));
        router.add("PUT", "/api/user", wrap(true, users::update));
        router.add("GET", "/api/videos", wrap(true, videos::list));
        router.add("POST", "/api/upload-video", wrap(true, videos::upload));
        router.add("PUT", "/api/video/resize", wrap(true, videos::resize));
        router.add("PATCH", "/api/video/extract-audio", wrap(true, videos::audio));
        router.add("GET", "/api/get-video-asset", wrap(true, videos::asset));
        server = HttpServer.create(new InetSocketAddress(host, port), queueSize);
        executor = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(queueSize), new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(executor);
        server.createContext("/api", router);
        server.createContext("/", new StaticFileHandler(frontend));
    }

    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }

    private HttpHandler wrap(boolean authenticated, Action action) {
        return exchange -> {
            try {
                Session session = auth.session(exchange).orElse(null);
                if (authenticated && session == null) {
                    HttpResponse.error(exchange, mapper, 401, "INVALID_SESSION", "Authentication required."); return;
                }
                action.handle(exchange, session);
            } catch (HttpResponse.RequestException e) {
                if (exchange.getResponseCode() == -1) HttpResponse.error(exchange, mapper, e.status(), e.code(), "Request could not be processed.");
            } catch (StorageException e) {
                if (exchange.getResponseCode() == -1) HttpResponse.error(exchange, mapper, e.code() == io.grpc.Status.Code.RESOURCE_EXHAUSTED && !e.isTemporary() ? 413 : 503, "SERVICE_UNAVAILABLE", "Storage unavailable.");
            } catch (IllegalArgumentException e) {
                if (exchange.getResponseCode() == -1) HttpResponse.error(exchange, mapper, 400, "INVALID_REQUEST", "Invalid request.");
            } catch (IllegalStateException e) {
                if (exchange.getResponseCode() == -1) HttpResponse.error(exchange, mapper, 409, "CONFLICT", "Request conflicts with current state.");
            } catch (IOException e) {
                LOGGER.warning("HTTP operation failed");
                if (exchange.getResponseCode() == -1) HttpResponse.error(exchange, mapper, 503, "SERVICE_UNAVAILABLE", "Service unavailable.");
            } catch (RuntimeException e) {
                LOGGER.warning("HTTP operation failed unexpectedly");
                if (exchange.getResponseCode() == -1) HttpResponse.error(exchange, mapper, 500, "INTERNAL_ERROR", "Internal error.");
            } finally {
                exchange.close();
            }
        };
    }

    @Override public void close() { server.stop(1); executor.shutdownNow(); }

    @FunctionalInterface
    private interface Action { void handle(HttpExchange exchange, Session session) throws IOException; }
}
