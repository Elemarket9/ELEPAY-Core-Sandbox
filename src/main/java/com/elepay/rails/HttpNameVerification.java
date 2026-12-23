package com.elepay.rails;

import com.elepay.common.OutboundUrlGuard;
import java.net.URI;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One rail connected to an operator-configured account-enquiry service. */
final class HttpNameVerification implements NameVerification {
    private static final int MAX_RESPONSE_BYTES = 4096;
    private static final String SOURCE = "configured_account_enquiry";

    private final String rail;
    private final java.util.Set<String> networks;
    private final URI endpoint;
    private final RestClient client;
    private final ObjectMapper json;
    private final OutboundUrlGuard guard;
    private final long deadlineMs;
    // An unavailable enquiry service must not exhaust Core's request/transaction threads.
    private final Semaphore inFlight = new Semaphore(8);

    HttpNameVerification(String rail, java.util.Set<String> networks, URI endpoint, RestClient client, ObjectMapper json, OutboundUrlGuard guard, long deadlineMs) {
        this.rail = rail;
        this.networks = java.util.Set.copyOf(networks);
        this.endpoint = endpoint;
        this.client = client;
        this.json = json;
        this.guard = guard;
        this.deadlineMs = deadlineMs;
    }

    record Enquiry(String rail, String network, String account) {}

    @Override
    public String rail() { return rail; }

    @Override
    public java.util.Set<String> networks() { return networks; }

    @Override
    public Result verify(String network, String account) {
        if (!networks.isEmpty() && !networks.contains(network)) return Result.unavailable(SOURCE);
        if (!inFlight.tryAcquire()) return Result.unavailable(SOURCE);
        // Socket timeouts apply to individual reads. A slow peer (or DNS) can otherwise hold a
        // money transaction open indefinitely. Wait on a hard end-to-end deadline instead.
        // Keep the permit until the worker actually exits, even when cancellation cannot stop I/O.
        var task = new FutureTask<Result>(() -> enquire(network, account));
        try {
            Thread.ofVirtual().name("account-name-enquiry").start(() -> {
                try { task.run(); }
                finally { inFlight.release(); }
            });
        } catch (RuntimeException | Error startFailure) {
            inFlight.release();
            throw startFailure;
        }
        try {
            return task.get(deadlineMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            return Result.unavailable(SOURCE);
        } catch (TimeoutException | ExecutionException unavailable) {
            task.cancel(true);
            return Result.unavailable(SOURCE);
        }
    }

    private Result enquire(String network, String account) {
        try {
            guard.validatePartnerEgress(endpoint.toString());
            var request = new Enquiry(rail, network, account);
            return client.post().uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                    .body(request)
                    .exchange((ignored, response) -> {
                        if (response.getStatusCode().value() != 200) return Result.unavailable(SOURCE);
                        MediaType contentType = response.getHeaders().getContentType();
                        if (contentType == null || !MediaType.APPLICATION_JSON.isCompatibleWith(contentType)) {
                            return Result.unavailable(SOURCE);
                        }
                        byte[] body = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
                        if (body.length > MAX_RESPONSE_BYTES) return Result.unavailable(SOURCE);
                        JsonNode reply = json.readerFor(JsonNode.class)
                                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                                      DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                .readValue(body);
                        if (reply == null || !reply.isObject() || !rail.equals(text(reply, "rail"))
                                || !network.equals(text(reply, "network"))
                                || !account.equals(text(reply, "account"))) return Result.unavailable(SOURCE);
                        String status = text(reply, "status");
                        if ("not_found".equals(status) && (reply.path("registeredName").isMissingNode()
                                || reply.path("registeredName").isNull())) {
                            return new Result(Outcome.NOT_FOUND, null, SOURCE);
                        }
                        if (!"verified".equals(status)) return Result.unavailable(SOURCE);
                        String name = AccountNamePreview.registeredName(
                                new Result(Outcome.VERIFIED, text(reply, "registeredName"), SOURCE));
                        return name == null ? Result.unavailable(SOURCE) : new Result(Outcome.VERIFIED, name, SOURCE);
                    });
        } catch (RuntimeException unavailable) {
            // Provider errors (including malformed JSON) are never authoritative verification.
            return Result.unavailable(SOURCE);
        }
    }

    private static String text(JsonNode reply, String field) {
        JsonNode value = reply.path(field);
        return value.isString() ? value.asString() : null;
    }
}
