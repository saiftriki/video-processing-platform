package com.videoplatform.mainserver.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.Map;

public final class HttpResponse {
    private HttpResponse() { }

    public static void json(HttpExchange exchange, ObjectMapper mapper, int status, Object value) throws IOException {
        byte[] body = mapper.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    public static void error(HttpExchange exchange, ObjectMapper mapper, int status, String code, String message) throws IOException {
        json(exchange, mapper, status, Map.of("code", code, "message", message));
    }

    public static JsonNode readJson(HttpExchange exchange, ObjectMapper mapper, int limit) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) throw new RequestException(415, "UNSUPPORTED_MEDIA_TYPE");
        byte[] bytes = exchange.getRequestBody().readNBytes(limit + 1);
        if (bytes.length > limit) throw new RequestException(413, "REQUEST_TOO_LARGE");
        try {
            ObjectMapper strict = mapper.copy().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            JsonNode node = strict.readTree(bytes);
            if (node == null || !node.isObject()) throw new RequestException(400, "INVALID_REQUEST");
            return node;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RequestException(400, "INVALID_REQUEST");
        }
    }

    public static void fields(JsonNode node, java.util.Set<String> allowed) throws RequestException {
        var names = node.fieldNames();
        while (names.hasNext()) if (!allowed.contains(names.next())) throw new RequestException(400, "INVALID_REQUEST");
    }

    public static final class RequestException extends IOException {
        private final int status;
        private final String code;
        public RequestException(int status, String code) { this.status = status; this.code = code; }
        public int status() { return status; }
        public String code() { return code; }
    }
}
