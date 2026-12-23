package com.elepay.ussd;

import com.elepay.common.ApiException;
import com.elepay.common.CallbackAuthenticity;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * USSD gateway entry point. A mobile-network or aggregator USSD connection
 * forwards each session step here. The {@code generic} protocol is JSON
 * ({@code sessionId}, {@code msisdn}, {@code input}, {@code type}: start,
 * continue or end) signed with {@code X-Ussd-Signature} = hex(HMAC-SHA256(secret,
 * body)), and returns {@code message} and {@code end}. Network-specific
 * gateway formats are added as further adapters when a connection is
 * contracted. The gateway is disabled unless its secret is configured.
 */
@RestController
class UssdGateways {
    private final UssdMenu menu;
    private final ObjectMapper json;
    private final JdbcClient db;
    private final String genericSecret;
    private final String merchantSecret;

    UssdGateways(UssdMenu menu, ObjectMapper json, JdbcClient db,
                 @Value("${elepay.ussd.generic.secret:}") String genericSecret,
                 @Value("${elepay.ussd.merchant-bills.secret:}") String merchantSecret) {
        this.menu = menu;
        this.json = json;
        this.db = db;
        this.genericSecret = genericSecret;
        this.merchantSecret = merchantSecret;
        if (!merchantSecret.isBlank() && merchantSecret.equals(genericSecret)) {
            throw new IllegalArgumentException("Wallet USSD and merchant bill USSD must use different gateway credentials");
        }
    }

    @PostMapping("/v1/ussd/generic")
    public Map<String, Object> generic(@RequestBody String body,
                                       @RequestHeader(value = "X-Ussd-Signature", required = false) String signature,
                                       @RequestHeader(value = "X-Ussd-Timestamp", required = false) String timestamp,
                                       @RequestHeader(value = "X-Ussd-Nonce", required = false) String nonce) {
        return dispatch(body, signature, timestamp, nonce, false);
    }

    @PostMapping("/v1/ussd/merchant-bills")
    public Map<String, Object> merchantBills(@RequestBody String body,
            @RequestHeader(value = "X-Ussd-Signature", required = false) String signature,
            @RequestHeader(value = "X-Ussd-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Ussd-Nonce", required = false) String nonce) {
        return dispatch(body, signature, timestamp, nonce, true);
    }

    private Map<String, Object> dispatch(String body, String signature, String timestamp, String nonce, boolean merchant) {
        String secret = merchant ? merchantSecret : genericSecret;
        if (secret.isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "ussd_not_connected", "No USSD gateway is connected");
        }
        String gateway = merchant ? "merchant-bills" : "generic";
        try {
            CallbackAuthenticity.verifyScoped("ussd:" + gateway, secret, Map.of(
                    "x-callback-timestamp", timestamp == null ? "" : timestamp,
                    "x-callback-nonce", nonce == null ? "" : nonce,
                    "x-ussd-signature", signature == null ? "" : signature
            ), body, "x-ussd-signature");
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_signature", "Invalid gateway signature");
        }
        JsonNode node;
        try {
            node = json.readTree(body);
        } catch (tools.jackson.core.JacksonException e) {
            throw ApiException.badRequest("invalid_json", "USSD gateway request body must be valid JSON");
        }
        if (node == null || !node.isObject()) {
            throw ApiException.badRequest("invalid_json", "USSD gateway request body must be a JSON object");
        }
        String sessionId = node.path("sessionId").asString("").trim();
        if (sessionId.isEmpty()) {
            throw ApiException.badRequest("session_id_required", "USSD sessionId is required");
        }
        if (sessionId.length() > 128) {
            throw ApiException.badRequest("invalid_session_id", "USSD sessionId is too long");
        }
        String type = node.path("type").asString("continue").trim();
        if (!type.equals("start") && !type.equals("continue") && !type.equals("end")) {
            throw ApiException.badRequest("invalid_ussd_type", "USSD type must be start, continue, or end");
        }
        int stored = db.sql("INSERT INTO callback_replay_nonce (nonce) VALUES (:n) ON CONFLICT DO NOTHING")
                .param("n", "ussd:" + gateway + ":" + nonce).update();
        if (stored == 0) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "replayed_callback", "This gateway request was already used");
        }
        String msisdn = node.path("msisdn").asString("");
        if (type.equals("end")) {
            menu.end(gateway, sessionId, msisdn);
            return Map.of("message", "", "end", true);
        }
        var request = new UssdMenu.Request(gateway, sessionId, msisdn, node.path("input").asString(""), type.equals("start"));
        var response = merchant ? menu.handleMerchant(request, node.path("extension").asString(""))
                : menu.handle(request);
        return Map.of("message", response.message(), "end", response.end());
    }

    private long nonceRetentionSeconds = 3600;
    private com.elepay.common.ScheduledJobLock jobLock;

    /** A signed request is refused once its timestamp leaves the window, so a nonce older than that is spent. */
    @org.springframework.beans.factory.annotation.Autowired
    void setNonceCleanup(@Value("${elepay.callbacks.window-seconds:300}") long windowSeconds,
                         @org.springframework.beans.factory.annotation.Autowired(required = false)
                         com.elepay.common.ScheduledJobLock jobLock) {
        this.nonceRetentionSeconds = Math.max(3600, windowSeconds * 2 + 1);
        this.jobLock = jobLock;
    }

    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${elepay.ussd.nonce-cleanup-ms:900000}",
            initialDelayString = "${elepay.ussd.nonce-cleanup-ms:900000}")
    void purgeUsedNonces() {
        if (jobLock != null) jobLock.runIfLeader("ussd-nonce-cleanup", this::purgeUsedNoncesNow);
        else purgeUsedNoncesNow();
    }

    int purgeUsedNoncesNow() {
        int total = 0;
        for (int batch = 0; batch < 20; batch++) {
            int deleted = db.sql("""
                    DELETE FROM callback_replay_nonce
                    WHERE ctid IN (
                        SELECT ctid FROM callback_replay_nonce
                        WHERE nonce LIKE 'ussd:%' AND seen_at < now() - make_interval(secs => :seconds)
                        LIMIT 10000
                    )""")
                    .param("seconds", nonceRetentionSeconds).update();
            total += deleted;
            if (deleted < 10_000) break;
        }
        return total;
    }

    static String sign(String secret, String timestamp, String nonce, String body) {
        return com.elepay.common.HmacVerification.computeHex(secret, timestamp + "." + nonce + "." + body);
    }
}
