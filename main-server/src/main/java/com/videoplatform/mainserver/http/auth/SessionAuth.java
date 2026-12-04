package com.videoplatform.mainserver.http.auth;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsExchange;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.model.Session;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

public final class SessionAuth {
    private final DB db;
    private final Duration duration;
    private final SecureRandom random = new SecureRandom();

    public SessionAuth(DB db, Duration duration) {
        if (db == null || duration == null || duration.isNegative() || duration.isZero()) throw new IllegalArgumentException("Invalid session configuration");
        this.db = db;
        this.duration = duration;
    }

    public Optional<Session> session(HttpExchange exchange) {
        String token = token(exchange);
        return token == null ? Optional.empty() : db.findSession(token);
    }

    public void login(HttpExchange exchange, int userId) throws IOException {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.createSession(new Session(token, userId, Instant.now().plus(duration)));
        exchange.getResponseHeaders().add("Set-Cookie", cookie(exchange, token, duration.toSeconds()));
    }

    public void logout(HttpExchange exchange) throws IOException {
        String token = token(exchange);
        if (token != null) db.deleteSession(token);
        exchange.getResponseHeaders().add("Set-Cookie", cookie(exchange, "", 0));
    }

    private String token(HttpExchange exchange) {
        String found = null;
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String part : header.split(";")) {
                String value = part.trim();
                if (value.startsWith("session=")) {
                    if (found != null) return null;
                    found = value.substring("session=".length());
                }
            }
        }
        return found != null && found.matches("[A-Za-z0-9_-]{43}") ? found : null;
    }

    private String cookie(HttpExchange exchange, String value, long maxAge) {
        return "session=" + value + "; HttpOnly; SameSite=Strict; Path=/; Max-Age=" + maxAge
                + (exchange instanceof HttpsExchange ? "; Secure" : "");
    }
}
