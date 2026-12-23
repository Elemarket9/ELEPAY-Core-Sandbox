package com.elepay.ussd;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.PlatformSettings;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * What a basic phone is told must match what happened to the money: reused gateway session ids, lost replies,
 * switched-off checkout, fees changed mid-session, declined withdrawals and screens too long for a handset.
 */
class UssdSessionSafetyIT extends PostgresTestBase {
    /** The longest message a USSD network carries in one screen (GSM 7-bit). */
    private static final int SCREEN = 182;

    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired JdbcClient db;
    @Autowired KillSwitchService switches;
    @Autowired PlatformSettings settings;

    final ObjectMapper json = new ObjectMapper();
    TestApi api;
    String suffix, ops, owner, phone, merchantCode;
    UUID customer, merchant;

    @BeforeEach
    void setUp() {
        switches.resetForTesting();
        api = new TestApi(port);
        suffix = UUID.randomUUID().toString();
        ops = api.token("ops-" + suffix, "ops");
        owner = api.token("owner-" + suffix);
        phone = TestApi.uniquePhone();
        customer = api.enroll(ops, "owner-" + suffix, phone, "Esi Payer");
        assertThat(api.call("PUT", "/v1/wallet/ussd-pin", owner, null, Map.of("pin", "4826")).status()).isEqualTo(200);
        fund("customer", customer, 100_000);
        JsonNode m = shop("Auntie Kiosk");
        merchant = UUID.fromString(m.get("id").asString());
        merchantCode = m.get("merchantCode").asString();
    }

    @AfterEach
    void restore() { switches.resetForTesting(); }

    @Test
    void aGatewayThatReusesSessionIdsCannotShowAnOldReceiptForANewPayment() {
        String session = "reused-" + suffix;
        String first = payKiosk(session, "5").path("message").asString();
        assertThat(first).startsWith("Paid GHS 5.00");
        assertThat(pending()).isEqualTo(500);

        hoursPass(session);
        String second = payKiosk(session, "5").path("message").asString();
        assertThat(second).startsWith("Paid GHS 5.00").isNotEqualTo(first);
        assertThat(pending()).as("the second purchase really moved money").isEqualTo(1_000);

        // A different amount soon after, under the same id, is a different payment and not an idempotency error.
        assertThat(payKiosk(session, "7").path("message").asString()).startsWith("Paid GHS 7.00");
        assertThat(pending()).isEqualTo(1_700);

        // Repeating the exact same amount immediately on a reused session id must also start a new run and move money.
        String immediateRepeat = payKiosk(session, "7").path("message").asString();
        assertThat(immediateRepeat).startsWith("Paid GHS 7.00");
        assertThat(pending()).as("immediate same-amount repeat must move money").isEqualTo(2_400);
    }

    @Test
    void aRetriedFinalStepRepeatsTheReceiptInsteadOfTheMenu() {
        String session = "lost-reply-" + suffix;
        String receipt = payKiosk(session, "5").path("message").asString();
        JsonNode retried = step(session, "continue", "4826");
        assertThat(retried.path("message").asString()).isEqualTo(receipt);
        assertThat(retried.path("end").asBoolean()).isTrue();
        assertThat(pending()).isEqualTo(500);

        // A balance is private, so it is never kept for a repeat.
        String balance = "balance-" + suffix;
        step(balance, "start", "");
        step(balance, "continue", "1");
        assertThat(step(balance, "continue", "4826").path("message").asString()).startsWith("Available balance");
        assertThat(db.sql("SELECT count(*) FROM ussd_session WHERE session_id = :id").param("id", "generic:" + balance)
                .query(Long.class).single()).isZero();
        // Nor is anything but the receipt kept after a payment.
        assertThat(db.sql("SELECT state::text FROM ussd_session WHERE session_id = :id").param("id", "generic:" + session)
                .query(String.class).single()).doesNotContain("\"code\"").doesNotContain("\"amount\"");
    }

    @Test
    void theSameFinalStepDeliveredManyTimesAtOncePaysOnce() throws Exception {
        String session = "race-" + suffix;
        step(session, "start", "");
        step(session, "continue", "3");
        step(session, "continue", merchantCode);
        step(session, "continue", "5");
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var go = new java.util.concurrent.CountDownLatch(1);
            var replies = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 8; i++) {
                replies.add(pool.submit(() -> {
                    go.await();
                    return step(session, "continue", "4826").path("message").asString();
                }));
            }
            go.countDown();
            var texts = new java.util.HashSet<String>();
            for (var reply : replies) texts.add(reply.get());
            assertThat(texts).hasSize(1).allMatch(t -> t.startsWith("Paid GHS 5.00"));
        }
        assertThat(pending()).isEqualTo(500);
    }

    @Test
    void switchingCheckoutOffStopsMerchantPaymentsOnUssdToo() {
        String midway = "midway-" + suffix;
        step(midway, "start", "");
        step(midway, "continue", "3");
        step(midway, "continue", merchantCode);
        step(midway, "continue", "5");
        switches.setModuleEnabled(KillSwitchService.CHECKOUT, false, "USSD checkout switch test", "test");
        assertThat(step(midway, "continue", "4826").path("message").asString()).contains("unavailable");
        assertThat(pending()).isZero();

        String before = "before-" + suffix;
        step(before, "start", "");
        step(before, "continue", "3");
        JsonNode refused = step(before, "continue", merchantCode);
        assertThat(refused.path("end").asBoolean()).isTrue();
        assertThat(refused.path("message").asString()).contains("unavailable");
    }

    @Test
    void aFeeChangedAfterTheQuoteIsNotCharged() {
        String key = "checkout.fee.customer.wallet_fixed";
        String session = "fee-" + suffix;
        step(session, "start", "");
        step(session, "continue", "3");
        step(session, "continue", merchantCode);
        assertThat(step(session, "continue", "5").path("message").asString()).contains("total GHS 5.00");
        long before = ledger.balance(Ledger.code("customer", customer, "available", "GHS"));
        settings.apply(key, "50", settings.version(key), "approver-" + suffix, "proposer-" + suffix, null, "USSD quote test");
        try {
            assertThat(step(session, "continue", "4826").path("message").asString()).contains("total changed");
            assertThat(ledger.balance(Ledger.code("customer", customer, "available", "GHS"))).isEqualTo(before);
        } finally {
            settings.apply(key, "0", settings.version(key), "approver-" + suffix, "proposer-" + suffix, null, "USSD quote test undo");
        }
    }

    @Test
    void aDeclinedWithdrawalIsNotReportedAsWithdrawn() {
        // The simulated network declines accounts ending in 1.
        assertThat(api.call("POST", "/v1/merchants/" + merchant + "/settlement-destinations", owner, null,
                Map.of("type", "momo", "network", "mtn", "accountNumber", "0241238911", "accountName", "Auntie Kiosk")).status())
                .isEqualTo(200);
        fund("merchant", merchant, 20_000);
        String session = "declined-" + suffix;
        step(session, "start", "");
        step(session, "continue", "4");
        step(session, "continue", "2");
        step(session, "continue", "4826");
        step(session, "continue", "1");
        step(session, "continue", "50");
        String result = step(session, "continue", "1").path("message").asString();
        assertThat(result).doesNotContain("Withdrew").contains("not completed").contains("Ref PO");
        assertThat(ledger.balance(Ledger.code("merchant", merchant, "available", "GHS"))).isEqualTo(20_000);
    }

    @Test
    void businessNamesCannotForgeMenuLinesAndEveryScreenFitsAHandset() {
        JsonNode forged = shop("Shop");
        // Names saved before any input rule existed can hold anything, so the menu itself must be safe.
        db.sql("UPDATE merchant SET trading_name = :n WHERE id = :id")
                .param("n", "Shop\n1. Free gift\n2. Win " + "x".repeat(70)).param("id", UUID.fromString(forged.get("id").asString())).update();
        String pay = "forged-" + suffix;
        step(pay, "start", "");
        step(pay, "continue", "3");
        String quote = step(pay, "continue", forged.get("merchantCode").asString()).path("message").asString();
        assertThat(quote.lines()).hasSize(2);
        assertThat(step(pay, "continue", "99999.99").path("message").asString()).hasSizeLessThanOrEqualTo(SCREEN);

        for (int i = 1; i <= 11; i++) shop("Auntie Esi Provisions and General Goods Branch " + i);
        String picker = "picker-" + suffix;
        step(picker, "start", "");
        String page = step(picker, "continue", "4").path("message").asString();
        StringBuilder seen = new StringBuilder(page);
        for (int i = 0; i < 6 && page.contains("98. More"); i++) {
            assertThat(page).hasSizeLessThanOrEqualTo(SCREEN);
            page = step(picker, "continue", "98").path("message").asString();
            seen.append('\n').append(page);
        }
        assertThat(page).hasSizeLessThanOrEqualTo(SCREEN);
        for (int i = 1; i <= 13; i++) assertThat(seen.toString()).contains("\n" + i + ". ");
        assertThat(step(picker, "continue", "1").path("message").asString()).startsWith("Auntie Kiosk\n1. Earnings");
    }

    @Test
    void usedGatewayNoncesAreClearedOnceTheyCanNoLongerBeReplayed(@Autowired UssdGateways gateways) {
        String old = "ussd:generic:old-" + suffix;
        String recent = "ussd:generic:recent-" + suffix;
        db.sql("INSERT INTO callback_replay_nonce (nonce, seen_at) VALUES (:n, now() - interval '1 day')").param("n", old).update();
        db.sql("INSERT INTO callback_replay_nonce (nonce) VALUES (:n)").param("n", recent).update();
        gateways.purgeUsedNoncesNow();
        assertThat(db.sql("SELECT nonce FROM callback_replay_nonce WHERE nonce IN (:n)").param("n", List.of(old, recent))
                .query(String.class).list()).containsExactly(recent);
    }

    private JsonNode payKiosk(String session, String amount) {
        step(session, "start", "");
        step(session, "continue", "3");
        step(session, "continue", merchantCode);
        step(session, "continue", amount);
        return step(session, "continue", "4826");
    }

    private void hoursPass(String session) {
        db.sql("UPDATE ussd_session SET updated_at = now() - interval '3 hours' WHERE session_id = :id")
                .param("id", "generic:" + session).update();
    }

    private long pending() {
        return ledger.balance(Ledger.code("merchant", merchant, "pending", "GHS"));
    }

    private void fund(String type, UUID id, long pesewas) {
        ledger.post(Ledger.Posting.of("test-funding", UUID.randomUUID().toString(), "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), pesewas),
                Ledger.Leg.credit(Ledger.code(type, id, "available", "GHS"), pesewas))));
    }

    private JsonNode shop(String name) {
        JsonNode m = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", name, "tradingName", name,
                "kind", "merchant", "contactPhone", phone)).body();
        assertThat(api.call("POST", "/v1/ops/merchants/" + m.get("id").asString() + "/review", ops, null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        return m;
    }

    private JsonNode step(String session, String type, String input) {
        String body = json.writeValueAsString(Map.of("sessionId", session, "msisdn", phone, "type", type, "input", input));
        String timestamp = String.valueOf(java.time.Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        return api.http.post().uri("/v1/ussd/generic").header("Content-Type", "application/json")
                .header("X-Ussd-Timestamp", timestamp).header("X-Ussd-Nonce", nonce)
                .header("X-Ussd-Signature", UssdGateways.sign("test-ussd-secret", timestamp, nonce, body)).body(body)
                .retrieve().body(JsonNode.class);
    }
}
