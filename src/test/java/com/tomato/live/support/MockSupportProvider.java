package com.tomato.live.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class MockSupportProvider implements AutoCloseable {

    static final String MOCK_REJECTION_BODY = "private mock response that must never reach logs";
    private static final List<List<SignedCall>> SIGNED_ROUNDS = List.of(
            List.of(new SignedCall("call_order", "get_order_status", " mock-order+/==\t"),
                    new SignedCall("call_dispatch", "get_dispatch_status", "mock-dispatch+/==")),
            List.of(new SignedCall("call_delay", "classify_delay", "mock-delay+/=="),
                    new SignedCall("call_tracking", "get_tracking_snapshot", null)));

    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    final AtomicInteger unexpected = new AtomicInteger();
    volatile String substituteId;
    volatile Scenario scenario = Scenario.RATE_LIMIT;
    volatile CountDownLatch waiting = new CountDownLatch(1);
    volatile CountDownLatch release = new CountDownLatch(1);

    MockSupportProvider() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        server.setExecutor(executor);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    void use(Scenario next) {
        release.countDown();
        requests.clear();
        unexpected.set(0);
        scenario = next;
        waiting = new CountDownLatch(1);
        release = new CountDownLatch(1);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("POST")
                    || !"Bearer local-mock-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                unexpected.incrementAndGet();
                reply(exchange, 401, "{}");
                return;
            }
            JsonNode incoming = json.readTree(exchange.getRequestBody());
            requests.add(incoming);
            Scenario current = scenario;
            switch (current) {
                case RATE_LIMIT -> reply(exchange, 429, "{\"error\":\"mock internal rate-limit detail\"}");
                case SERVER_ERROR -> reply(exchange, 500, "{\"error\":\"mock internal server detail\"}");
                case MALFORMED -> reply(exchange, 200, "{malformed");
                case OVERSIZED -> reply(exchange, 200, "x".repeat(40_000));
                case TRANSPORT_FAILURE -> { } // Close before sending headers.
                case UNEXPECTED_FINISH -> completion(exchange, "private mock finish value", Map.of("role", "assistant"));
                case TOKEN_LIMIT -> completion(exchange, "length", Map.of("role", "assistant"));
                case UNGROUNDED -> finish(exchange, "Your order was delivered.");
                case UNSUPPORTED -> toolCalls(exchange, List.of(tool("call_x", "cancel_order", "{}")));
                case SUBSTITUTION -> toolCalls(exchange, List.of(
                        tool("call_x", "get_order_status", "{\"order_id\":\"" + substituteId + "\"}")));
                case INVALID_ARGUMENTS -> toolCalls(exchange, List.of(tool("call_x", "classify_delay", "[]")));
                case MANY_CALLS -> toolCalls(exchange, java.util.stream.IntStream.range(0, 9)
                        .mapToObj(index -> tool("call_" + index, "classify_delay", "{}")).toList());
                case LOOP -> toolCalls(exchange, List.of(tool("call_" + requests.size(), "classify_delay", "{}")));
                case SIGNED_SUCCESS, SIGNED_REJECTION -> signed(exchange, incoming, current == Scenario.SIGNED_REJECTION);
                case SIGNATURE_WRONG_TYPE -> badSignature(exchange, List.of("not a scalar"));
                case SIGNATURE_TOO_LONG -> badSignature(exchange, "s".repeat(16_385));
                case SIGNATURE_BLANK -> badSignature(exchange, " \t ");
                case SLOW_BODY -> {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                    waiting.countDown();
                    waitForRelease();
                }
                case SUCCESS, CONTRADICTION, BLOCKED_SUCCESS -> {
                    JsonNode classified = classification(incoming);
                    if (classified == null) {
                        if (current == Scenario.BLOCKED_SUCCESS) {
                            waiting.countDown();
                            waitForRelease();
                        }
                        toolCalls(exchange, List.of(tool("call_order", "get_order_status", "{}"),
                                tool("call_dispatch", "get_dispatch_status", "{}"),
                                tool("call_tracking", "get_tracking_snapshot", "{}"),
                                tool("call_delay", "classify_delay", "{}")));
                    } else if (current == Scenario.CONTRADICTION) {
                        finish(exchange, "Your order was delivered.\nYour ETA is two minutes.");
                    } else {
                        finishWithApprovedLines(exchange, classified);
                    }
                }
            }
        }
    }

    private void signed(HttpExchange exchange, JsonNode incoming, boolean rejectContinuation) throws IOException {
        List<JsonNode> history = new ArrayList<>();
        for (JsonNode message : incoming.path("messages")) {
            if (message.path("role").asString("").equals("assistant")) {
                history.add(message.path("tool_calls"));
            }
        }
        if (history.size() > SIGNED_ROUNDS.size() || !matchesSignedHistory(history)) {
            unexpected.incrementAndGet();
            rejectSignedContinuation(exchange, 400);
        } else if (rejectContinuation && !history.isEmpty()) {
            rejectSignedContinuation(exchange, 422);
        } else if (history.size() < SIGNED_ROUNDS.size()) {
            toolCalls(exchange, SIGNED_ROUNDS.get(history.size()).stream().map(SignedCall::wire).toList());
        } else {
            finishWithApprovedLines(exchange, classification(incoming));
        }
    }

    private void rejectSignedContinuation(HttpExchange exchange, int status) throws IOException {
        reply(exchange, status, json.writeValueAsString(Map.of("error", MOCK_REJECTION_BODY)));
    }

    private static boolean matchesSignedHistory(List<JsonNode> history) {
        for (int round = 0; round < history.size(); round++) {
            List<SignedCall> expected = SIGNED_ROUNDS.get(round);
            JsonNode calls = history.get(round);
            if (!calls.isArray() || calls.size() != expected.size()) {
                return false;
            }
            for (int index = 0; index < expected.size(); index++) {
                if (!expected.get(index).matches(calls.get(index))) {
                    return false;
                }
            }
        }
        return true;
    }

    private void badSignature(HttpExchange exchange, Object signature) throws IOException {
        Map<String, Object> call = new HashMap<>(tool("call_delay", "classify_delay", "{}"));
        call.put("extra_content", Map.of("google", Map.of("thought_signature", signature)));
        toolCalls(exchange, List.of(call));
    }

    private void finishWithApprovedLines(HttpExchange exchange, JsonNode classified) throws IOException {
        List<String> lines = new ArrayList<>();
        classified.path("answer_lines").path("required").forEach(line -> lines.add(line.asString()));
        finish(exchange, String.join("\n", lines.reversed()));
    }

    private JsonNode classification(JsonNode request) {
        for (JsonNode message : request.path("messages")) {
            if (message.path("tool_call_id").asString("").equals("call_delay")) {
                return json.readTree(message.path("content").asString());
            }
        }
        return null;
    }

    private void waitForRelease() {
        try {
            release.await(8, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static Map<String, Object> tool(String id, String name, String arguments) {
        return Map.of("id", id, "type", "function", "function", Map.of("name", name, "arguments", arguments));
    }

    private void toolCalls(HttpExchange exchange, List<Map<String, Object>> calls) throws IOException {
        completion(exchange, "tool_calls", Map.of("role", "assistant", "tool_calls", calls));
    }

    private void finish(HttpExchange exchange, String answer) throws IOException {
        completion(exchange, "stop", Map.of("role", "assistant", "content", answer));
    }

    private void completion(HttpExchange exchange, String finish, Map<String, ?> message) throws IOException {
        reply(exchange, 200, json.writeValueAsString(Map.of("choices",
                List.of(Map.of("message", message, "finish_reason", finish)))));
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        release.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    enum Scenario {
        SUCCESS, RATE_LIMIT, SERVER_ERROR, MALFORMED, OVERSIZED, TRANSPORT_FAILURE, UNEXPECTED_FINISH, TOKEN_LIMIT,
        UNGROUNDED, UNSUPPORTED, INVALID_ARGUMENTS, SUBSTITUTION, CONTRADICTION, LOOP, MANY_CALLS, SLOW_BODY,
        BLOCKED_SUCCESS, SIGNED_SUCCESS, SIGNED_REJECTION, SIGNATURE_WRONG_TYPE, SIGNATURE_TOO_LONG, SIGNATURE_BLANK
    }

    private record SignedCall(String id, String function, String signature) {
        Map<String, Object> wire() {
            Map<String, Object> call = new HashMap<>(tool(id, function, "{}"));
            if (signature != null) {
                call.put("extra_content", Map.of("google", Map.of("thought_signature", signature,
                        "ignored_note", "untrusted sibling"), "ignored_vendor", Map.of("data", "untrusted field")));
            }
            return call;
        }

        boolean matches(JsonNode call) {
            JsonNode fn = call.path("function");
            if (!id.equals(call.path("id").asString("")) || !"function".equals(call.path("type").asString(""))
                    || !function.equals(fn.path("name").asString("")) || !"{}".equals(fn.path("arguments").asString(""))) {
                return false;
            }
            JsonNode extra = call.path("extra_content");
            JsonNode google = extra.path("google");
            return signature == null ? extra.isMissingNode()
                    : extra.size() == 1 && google.size() == 1 && signature.equals(google.path("thought_signature").asString(""));
        }
    }
}
