package com.tomato.live.demo;

import com.tomato.live.testing.TestWebhook;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

public final class DemoHttp {
    static final String ACTORS = """
            {"customers":1,"restaurants":1,"riders":1,"rider_capacity":1,"near":{"lat":28,"lng":77}}
            """;
    static final String POINT = "{\"lat\":28,\"lng\":77}";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final int port;

    public DemoHttp(int port) {
        this.port = port;
    }

    public static String key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    public Reply post(String path, String token, String body, String... headers) {
        return request(path, token, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body), headers);
    }

    public Reply get(String path, String token) {
        return request(path, token, null);
    }

    private Reply request(String path, String token, HttpRequest.BodyPublisher body, String... headers) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (headers.length > 0) {
            request.headers(headers);
        }
        if (body != null) {
            request.header("Content-Type", "application/json").POST(body);
        }
        try {
            var reply = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(reply.statusCode(), reply.body().isBlank() ? json.nullNode() : json.readTree(reply.body()));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Test request interrupted");
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("Test request failed for " + path, ex);
        }
    }

    public Session demo(String invitation) {
        Reply created = post("/api/demo/sessions", null, null, "X-Demo-Invitation", invitation).expect(201);
        String admin = created.json().path("token").asString();
        var members = post("/api/demo/actors", admin, ACTORS).expect(201).json();
        var ids = new Members("/api/demo", actor(members, "customers"), actor(members, "restaurants"), actor(members, "riders"));
        return new Session(UUID.fromString(created.json().path("id").asString()), admin, ids);
    }

    public Members legacy() {
        var members = post("/api/eval/actors", null, ACTORS).expect(200).json();
        return new Members("/api", actor(members, "customers"), actor(members, "restaurants"), actor(members, "riders"));
    }

    private static Credential actor(JsonNode members, String group) {
        var actor = members.path(group).get(0);
        return new Credential(UUID.fromString(actor.path("id").asString()), actor.path("token").asString());
    }

    Reply order(Members members, UUID restaurant, String key) {
        return post(members.prefix() + "/orders", members.customer().token(), """
                {"restaurant_id":"%s","total":249.50,"delivery_lat":28.001,"delivery_lng":77.001}
                """.formatted(restaurant), "Idempotency-Key", key);
    }

    public UUID place(Members members) {
        return order(members, members.restaurant().id(), UUID.randomUUID().toString()).expect(201).id();
    }

    Reply status(Members members, UUID order, String status) {
        return post(members.prefix() + "/orders/" + order + "/status", members.restaurant().token(),
                "{\"status\":\"" + status + "\"}");
    }

    Reply pay(Session session, UUID order) {
        return post("/api/demo/orders/" + order + "/payments/simulate", session.admin(), null);
    }

    Reply externalPayment(UUID order) {
        String body = TestWebhook.event(UUID.randomUUID().toString(), order, "249.50");
        return post(TestWebhook.PATH, null, body, "X-Signature", TestWebhook.sign(body));
    }

    public void ping(Members members) {
        post(members.riderPath() + "/location", members.rider().token(), POINT).expect(204);
    }

    JsonNode offers(Members members) {
        return get(members.riderPath() + "/offers", members.rider().token()).expect(200).json().path("offers");
    }

    UUID awaitOffer(Members members, UUID order) {
        return await().atMost(Duration.ofSeconds(12)).until(() -> {
            for (JsonNode offer : offers(members)) {
                if (offer.path("order_id").asString().equals(order.toString())) {
                    return UUID.fromString(offer.path("offer_id").asString());
                }
            }
            return null;
        }, java.util.Objects::nonNull);
    }

    Reply accept(Members members, UUID offer) {
        return post(members.riderPath() + "/offers/" + offer + "/accept", members.rider().token(), null);
    }

    public record Reply(int code, JsonNode json) {
        public Reply expect(int expected) {
            assertThat(code).as("HTTP status for code %s", json.path("code").asString("")).isEqualTo(expected);
            return this;
        }

        public UUID id() {
            return UUID.fromString(json.path("id").asString());
        }
    }

    public record Credential(UUID id, String token) {
        @Override public String toString() { return id.toString(); }
    }
    public record Members(String prefix, Credential customer, Credential restaurant, Credential rider) {
        String riderPath() { return prefix + "/riders/" + rider.id(); }
    }
    public record Session(UUID id, String admin, Members members) {
        @Override public String toString() { return id.toString(); }
    }
}
