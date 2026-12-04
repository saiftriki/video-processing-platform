package com.videoplatform.mainserver.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public final class Router implements HttpHandler {
    private final Map<String, Map<String, HttpHandler>> routes = new LinkedHashMap<>();
    private final ObjectMapper mapper;
    private final Set<String> allowedOrigins;

    public Router(ObjectMapper mapper, Set<String> allowedOrigins) {
        this.mapper = mapper;
        this.allowedOrigins = Set.copyOf(allowedOrigins);
    }

    public void add(String method, String path, HttpHandler handler) {
        if (!path.startsWith("/api/") || routes.computeIfAbsent(path, ignored -> new LinkedHashMap<>()).putIfAbsent(method, handler) != null) {
            throw new IllegalArgumentException("Invalid or duplicate route");
        }
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        Map<String, HttpHandler> handlers = routes.get(path);
        if (handlers == null) {
            error(exchange, 404, "NOT_FOUND", "Route not found.");
            return;
        }
        HttpHandler handler = handlers.get(method);
        if (handler == null) {
            exchange.getResponseHeaders().set("Allow", String.join(", ", handlers.keySet()));
            error(exchange, 405, "METHOD_NOT_ALLOWED", "Method not allowed.");
            return;
        }
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (!method.equals("GET") && !method.equals("HEAD") && origin != null && !allowedOrigins.contains(origin)) {
            error(exchange, 403, "FORBIDDEN", "Origin is not allowed.");
            return;
        }
        handler.handle(exchange);
    }

    private void error(HttpExchange exchange, int status, String code, String message) throws IOException {
        try (exchange) {
            byte[] body = mapper.writeValueAsString(Map.of("code", code, "message", message)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
