package com.evendrop.fake;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A stand-in for the few Stripe calls Evendrop makes, for tests and large simulated crowds.
 * No money exists here. Like Stripe, it replays the saved answer when an idempotency key is
 * reused, including errors, and it may deliver an event more than once and in any order.
 *
 * <p>Two made-up payment methods cause trouble on purpose: {@code pm_fake_refused} fails when the
 * money is taken, and {@code pm_fake_reply_lost} takes the money but answers with an error.
 *
 * <p>Run it with {@code java src/test/java/com/evendrop/fake/FakeStripe.java}.
 */
public class FakeStripe implements AutoCloseable {

    private static final class Intent {
        final String id = "pi_" + UUID.randomUUID().toString().replace("-", "");
        final String secret = id + "_secret_" + UUID.randomUUID().toString().substring(0, 8);
        final long amount;
        String status = "requires_payment_method";
        String method = "";
        int charges;

        Intent(long amount) {
            this.amount = amount;
        }

        synchronized String json() {
            return """
                    {"id":"%s","object":"payment_intent","amount":%d,"amount_capturable":%d,"currency":"usd",\
                    "capture_method":"manual","client_secret":"%s","status":"%s","charges_made":%d}"""
                    .formatted(id, amount, status.equals("requires_capture") ? amount : 0, secret, status, charges);
        }
    }

    private record Answer(int status, String body) {
    }

    private final Map<String, Intent> intents = new ConcurrentHashMap<>();
    private final Map<String, Answer> savedAnswers = new ConcurrentHashMap<>();
    private final HttpServer server;
    private final HttpClient http = HttpClient.newHttpClient();
    private final String webhookSecret;
    private volatile List<URI> webhooks;
    /** How many times each event is delivered. */
    public volatile int deliveries;

    public FakeStripe(int port, String webhookSecret, List<URI> webhooks, int deliveries) throws IOException {
        this.webhookSecret = webhookSecret;
        this.webhooks = webhooks;
        this.deliveries = deliveries;
        this.server = HttpServer.create(new InetSocketAddress(port), 1_000);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    public static void main(String[] args) throws IOException {
        var env = System.getenv();
        List<URI> webhooks = Arrays.stream(env.get("WEBHOOK_URLS").split(",")).map(URI::create).toList();
        new FakeStripe(12111, env.get("WEBHOOK_SECRET"), webhooks,
                Integer.parseInt(env.getOrDefault("DELIVERIES", "1")));
        System.out.println("Fake Stripe is ready");
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void sendWebhooksTo(URI url) {
        webhooks = List.of(url);
    }

    public int chargesFor(String intentId) {
        return intents.get(intentId).charges;
    }

    public String statusOf(String intentId) {
        return intents.get(intentId).status;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            Map<String, String> form = form(exchange);
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            Answer answer = key == null
                    ? answer(request, form)
                    : savedAnswers.computeIfAbsent(key, k -> answer(request, form));
            byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*"); // the board page calls this
            exchange.sendResponseHeaders(answer.status(), body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private Answer answer(String request, Map<String, String> form) {
        String[] parts = request.split("[ /]+"); // METHOD v1 payment_intents id action
        if (request.equals("GET /stats")) {
            return stats();
        }
        if (parts.length < 3 || !parts[2].equals("payment_intents")) {
            return error(404, "invalid_request_error", "resource_missing");
        }
        if (parts.length == 3) {
            Intent intent = new Intent(Long.parseLong(form.get("amount")));
            intents.put(intent.id, intent);
            return new Answer(200, intent.json());
        }
        Intent intent = intents.get(parts[3]);
        if (intent == null) {
            return error(404, "invalid_request_error", "resource_missing");
        }
        return switch (parts.length == 5 ? parts[4] : "read") {
            case "read" -> new Answer(200, intent.json());
            case "confirm" -> confirm(intent, form.getOrDefault("payment_method", "pm_card_visa"));
            case "capture" -> capture(intent);
            case "cancel" -> cancel(intent);
            default -> error(404, "invalid_request_error", "resource_missing");
        };
    }

    /** The buyer approves the payment. In real life their browser does this with Stripe directly. */
    private Answer confirm(Intent intent, String method) {
        synchronized (intent) {
            if (!intent.status.equals("requires_payment_method")) {
                return error(400, "invalid_request_error", "payment_intent_unexpected_state");
            }
            intent.method = method;
            intent.status = "requires_capture";
        }
        String event = """
                {"id":"evt_%s","object":"event","api_version":"2026-12-16.endive","created":%d,\
                "type":"payment_intent.amount_capturable_updated","data":{"object":%s}}"""
                .formatted(UUID.randomUUID(), Instant.now().getEpochSecond(), intent.json());
        for (int i = 0; i < deliveries; i++) {
            Thread.startVirtualThread(() -> deliver(event));
        }
        return new Answer(200, intent.json());
    }

    private Answer capture(Intent intent) {
        synchronized (intent) {
            if (!intent.status.equals("requires_capture")) {
                return error(400, "invalid_request_error", "payment_intent_unexpected_state");
            }
            if (intent.method.equals("pm_fake_refused")) {
                intent.status = "requires_payment_method";
                return error(402, "card_error", "card_declined");
            }
            intent.charges++;
            intent.status = "succeeded";
            return intent.method.equals("pm_fake_reply_lost")
                    ? error(500, "api_error", "lost_reply")
                    : new Answer(200, intent.json());
        }
    }

    private Answer cancel(Intent intent) {
        synchronized (intent) {
            if (intent.status.equals("succeeded") || intent.status.equals("canceled")) {
                return error(400, "invalid_request_error", "payment_intent_unexpected_state");
            }
            intent.status = "canceled";
            return new Answer(200, intent.json());
        }
    }

    private Answer stats() {
        Map<String, Long> byStatus = intents.values().stream()
                .collect(Collectors.groupingBy(i -> i.status, Collectors.counting()));
        int most = intents.values().stream().mapToInt(i -> i.charges).max().orElse(0);
        int total = intents.values().stream().mapToInt(i -> i.charges).sum();
        return new Answer(200, "{\"charges\":%d,\"most_charges_on_one_payment\":%d,\"statuses\":{%s}}".formatted(total, most,
                byStatus.entrySet().stream().map(e -> "\"" + e.getKey() + "\":" + e.getValue())
                        .collect(Collectors.joining(","))));
    }

    /** Delivers after a random delay, and keeps trying until the receiver answers with success. */
    private void deliver(String event) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(200));
            for (int attempt = 0; attempt < 20; attempt++) {
                URI url = webhooks.get(ThreadLocalRandom.current().nextInt(webhooks.size()));
                try {
                    HttpRequest request = HttpRequest.newBuilder(url)
                            .header("Content-Type", "application/json")
                            .header("Stripe-Signature", sign(event, webhookSecret))
                            .POST(HttpRequest.BodyPublishers.ofString(event))
                            .build();
                    if (http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                        return;
                    }
                } catch (IOException e) {
                    // the receiver is down; try again below
                }
                Thread.sleep(500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static String sign(String body, String secret) {
        try {
            long time = Instant.now().getEpochSecond();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] signature = mac.doFinal((time + "." + body).getBytes(StandardCharsets.UTF_8));
            return "t=" + time + ",v1=" + HexFormat.of().formatHex(signature);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Answer error(int status, String type, String code) {
        return new Answer(status, "{\"error\":{\"type\":\"%s\",\"code\":\"%s\",\"message\":\"%s\"}}"
                .formatted(type, code, code));
    }

    private static Map<String, String> form(HttpExchange exchange) throws IOException {
        Map<String, String> form = new HashMap<>();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        for (String pair : body.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                form.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }
        return form;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
