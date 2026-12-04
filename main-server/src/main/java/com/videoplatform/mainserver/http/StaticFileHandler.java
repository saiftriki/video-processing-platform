package com.videoplatform.mainserver.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;

public final class StaticFileHandler implements HttpHandler {
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html; charset=utf-8", "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8", "svg", "image/svg+xml", "png", "image/png",
            "ico", "image/x-icon", "jpg", "image/jpeg", "jpeg", "image/jpeg", "webp", "image/webp");
    private final Path root;

    public StaticFileHandler(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String method = exchange.getRequestMethod();
            if (!method.equals("GET") && !method.equals("HEAD")) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if (path == null || path.startsWith("/api/") || path.equals("/api") || path.indexOf('\\') >= 0
                    || path.indexOf('\0') >= 0) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            Path target = root.resolve(path.substring(1)).normalize();
            if (!target.startsWith(root) || containsSymlink(target)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) && target.equals(root)) target = root.resolve("index.html");
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                String last = target.getFileName() == null ? "" : target.getFileName().toString();
                if (last.contains(".")) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                target = root.resolve("index.html");
            }
            if (containsSymlink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            String name = target.getFileName().toString();
            int dot = name.lastIndexOf('.');
            String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
            exchange.getResponseHeaders().set("Content-Type", TYPES.getOrDefault(extension, "application/octet-stream"));
            if (name.equals("index.html")) exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            long size = Files.size(target);
            if (method.equals("HEAD")) {
                exchange.getResponseHeaders().set("Content-Length", Long.toString(size));
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(200, size == 0 ? 0 : size);
                try (var input = Files.newInputStream(target); var output = exchange.getResponseBody()) {
                    input.transferTo(output);
                }
            }
        }
    }

    private boolean containsSymlink(Path target) {
        if (Files.isSymbolicLink(root)) return true;
        Path current = root;
        for (Path part : root.relativize(target)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) return true;
        }
        return false;
    }
}
