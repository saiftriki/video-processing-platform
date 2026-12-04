package com.videoplatform.mainserver.http.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.model.Session;
import com.videoplatform.mainserver.db.model.User;
import com.videoplatform.mainserver.http.HttpResponse;
import com.videoplatform.mainserver.http.auth.PasswordHasher;
import com.videoplatform.mainserver.http.auth.SessionAuth;
import java.io.IOException;
import java.util.Map;

public final class UserController {
    private final DB db;
    private final SessionAuth auth;
    private final PasswordHasher hasher;
    private final ObjectMapper mapper;
    private final int bodyLimit;

    public UserController(DB db, SessionAuth auth, PasswordHasher hasher, ObjectMapper mapper, int bodyLimit) {
        this.db = db; this.auth = auth; this.hasher = hasher; this.mapper = mapper; this.bodyLimit = bodyLimit;
    }

    public void login(HttpExchange exchange) throws IOException {
        JsonNode body = HttpResponse.readJson(exchange, mapper, bodyLimit);
        HttpResponse.fields(body, java.util.Set.of("username", "password"));
        String username = text(body, "username");
        String password = text(body, "password");
        User user = username == null ? null : db.findUserByUsername(username).orElse(null);
        if (user == null || password == null || !hasher.verify(password.toCharArray(), user.passwordHash())) {
            HttpResponse.error(exchange, mapper, 401, "INVALID_CREDENTIALS", "Invalid credentials."); return;
        }
        auth.login(exchange, user.id());
        HttpResponse.json(exchange, mapper, 200, Map.of("status", "success", "message", "Logged in."));
    }

    public void logout(HttpExchange exchange) throws IOException {
        auth.logout(exchange);
        exchange.sendResponseHeaders(204, -1);
    }

    public void get(HttpExchange exchange, Session session) throws IOException {
        User user = db.findUser(session.userId()).orElseThrow();
        HttpResponse.json(exchange, mapper, 200, Map.of("id", user.id(), "name", user.name(), "username", user.username()));
    }

    public void update(HttpExchange exchange, Session session) throws IOException {
        JsonNode body = HttpResponse.readJson(exchange, mapper, bodyLimit);
        HttpResponse.fields(body, java.util.Set.of("username", "name", "password"));
        String name = text(body, "name"), username = text(body, "username"), password = text(body, "password");
        if (name == null || name.isBlank() || username == null || username.isBlank() || (body.has("password") && (password == null || password.isEmpty()))) {
            throw new HttpResponse.RequestException(400, "INVALID_REQUEST");
        }
        String newHash = password == null ? null : hasher.hash(password.toCharArray());
        boolean taken;
        synchronized (db) {
            User current = db.findUser(session.userId()).orElseThrow();
            taken = db.findUserByUsername(username).filter(other -> other.id() != current.id()).isPresent();
            if (!taken) db.updateUser(new User(current.id(), name, username, newHash == null ? current.passwordHash() : newHash));
        }
        if (taken) { HttpResponse.error(exchange, mapper, 409, "USERNAME_TAKEN", "Username is already in use."); return; }
        HttpResponse.json(exchange, mapper, 200, Map.of("status", "success", "message", "Profile updated."));
    }

    private String text(JsonNode node, String key) {
        JsonNode value = node.get(key);
        return value != null && value.isTextual() ? value.textValue() : null;
    }
}
