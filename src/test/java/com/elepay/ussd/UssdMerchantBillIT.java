package com.elepay.ussd;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.rails.RailTransactions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@TestPropertySource(properties = {
        "elepay.ussd.merchant-bills.enabled=true",
        "elepay.ussd.merchant-bills.short-code=999",
        "elepay.ussd.merchant-bills.secret=test-merchant-ussd-secret",
        "elepay.ussd.merchant-bills.direct-dial-verified=true",
        "elepay.stage1.module.consumer-wallet.enabled=false"
})
class UssdMerchantBillIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired KillSwitchService switches;
    @Autowired RailTransactions rails;
    @Autowired Ledger ledger;
    @Autowired ObjectMapper json;

    @AfterEach void restore() { switches.resetForTesting(); }

    @Test
    void aFeaturePhonePaysTheSamePosBillWithoutAnElepayWallet() throws InterruptedException {
        switches.resetForTesting();
        switches.setModuleEnabled("consumer-wallet", false, "USSD guest payment test", "test");
        assertThat(switches.isConsumerWalletEnabled()).isFalse();
        var api = new TestApi(port);
        String suffix = UUID.randomUUID().toString();
        String owner = api.token("dial-owner-" + suffix);
        String reviewer = api.token("dial-reviewer-" + suffix, "ops");
        String shop = "Waakye Shop";
        var m = ok(api.call("POST", "/v1/merchants", owner, null, Map.of(
                "legalName", shop, "tradingName", shop, "kind", "merchant", "contactPhone", TestApi.uniquePhone())));
        String merchant = m.path("id").asString();
        String extension = m.path("merchantCode").asString();
        ok(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", reviewer, null, Map.of("decision", "approve")));
        var order = ok(api.call("POST", "/v1/pos/orders", owner, suffix, Map.of("merchantId", merchant,
                "discountPesewas", 0, "taxPesewas", 0, "tipPesewas", 0, "orderType", "TAKEAWAY", "items", List.of(Map.of("itemName", "Waakye", "quantity", 1,
                        "unitPricePesewas", 1_234, "discountPesewas", 0, "taxPesewas", 0)))));
        String orderPath = "/v1/pos/orders/" + order.path("id").asString();
        assertThat(ok(api.call("GET", "/v1/pos/tenders/available", owner, null, null))
                .path("ussdBillPayments").asBoolean()).isTrue();
        var offered = ok(api.call("POST", orderPath + "/digital-checkout/ussd", owner, null, null));
        String ref = offered.path("reference").asString();
        String billCode = offered.path("ussd").path("billCode").asString();
        assertThat(billCode).matches("[1-9][0-9]{11}");
        assertThat(offered.path("ussd").path("merchantExtension").asString()).isEqualTo(extension);
        assertThat(offered.path("ussd").path("dialCode").asString()).isEqualTo("*999#");
        var reopened = ok(api.call("POST", orderPath + "/digital-checkout/ussd", owner, null, null));
        assertThat(reopened.path("reference").asString()).isEqualTo(ref);
        assertThat(reopened.path("ussd").path("billCode").asString()).isEqualTo(billCode);

        String first = UUID.randomUUID().toString();
        assertThat(step(api, first, "start", "", "")).contains("merchant number");
        assertThat(step(api, first, "continue", extension, "")).contains("bill code");
        assertThat(step(api, first, "continue", billCode, "")).contains(shop, "GHS 12.34");
        // The default sandbox network list is read from the rendered options, not guessed.
        var available = ok(api.call("GET", "/v1/pos/tenders/available", owner, null, null)).path("momoNetworks");
        int mtn = 0;
        for (int i = 0; i < available.size(); i++) if ("mtn".equals(available.get(i).asString())) mtn = i + 1;
        assertThat(mtn).isPositive();
        assertThat(step(api, first, "continue", Integer.toString(mtn), "")).contains("Request mobile money approval").doesNotContain("PIN");
        assertThat(step(api, first, "continue", "1", "")).contains("mobile money approval prompt");
        assertThat(attempts(ref)).isEqualTo(1);
        assertThat(ok(api.call("GET", orderPath, owner, null, null)).path("paidPesewas").asLong()).isZero();

        String redial = UUID.randomUUID().toString();
        assertThat(step(api, redial, "start", "", extension)).contains("bill code");
        assertThat(step(api, redial, "continue", billCode, "")).contains("pending", "Do not pay again");
        rails.recover(100, true); // Ordinary sandbox confirmation; there is no external rail.
        for (int i = 0; i < 50; i++) {
            if ("PAID".equals(ok(api.call("GET", orderPath, owner, null, null)).path("status").asString())) break;
            Thread.sleep(100);
        }
        var paid = ok(api.call("GET", orderPath, owner, null, null));
        assertThat(paid.path("status").asString()).isEqualTo("PAID");
        assertThat(paid.path("paidPesewas").asLong()).isEqualTo(1_234);
        String later = UUID.randomUUID().toString();
        step(api, later, "start", "", extension);
        assertThat(step(api, later, "continue", billCode, "")).contains("is paid");
        assertThat(attempts(ref)).isEqualTo(1);
        assertThat(ledger.balance(Ledger.code("merchant", UUID.fromString(merchant), "pending", "GHS"))).isEqualTo(1_234);
    }

    @Test
    void forgedCallbacksAreRefusedAndASwitchedOffRailStartsNoCharge() {
        switches.resetForTesting();
        var api = new TestApi(port);
        String suffix = UUID.randomUUID().toString();
        String owner = api.token("dial-owner2-" + suffix);
        var m = ok(api.call("POST", "/v1/merchants", owner, null, Map.of(
                "legalName", "Kelewele Corner", "tradingName", "Kelewele Corner", "kind", "merchant", "contactPhone", TestApi.uniquePhone())));
        String merchant = m.path("id").asString();
        String extension = m.path("merchantCode").asString();
        ok(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("dial-rev2-" + suffix, "ops"), null, Map.of("decision", "approve")));
        var order = ok(api.call("POST", "/v1/pos/orders", owner, suffix, Map.of("merchantId", merchant,
                "discountPesewas", 0, "taxPesewas", 0, "tipPesewas", 0, "orderType", "TAKEAWAY", "items", List.of(Map.of("itemName", "Kelewele", "quantity", 1,
                        "unitPricePesewas", 900, "discountPesewas", 0, "taxPesewas", 0)))));
        var offered = ok(api.call("POST", "/v1/pos/orders/" + order.path("id").asString() + "/digital-checkout/ussd", owner, null, null));
        String ref = offered.path("reference").asString();
        String billCode = offered.path("ussd").path("billCode").asString();

        String body = json.writeValueAsString(Map.of("sessionId", UUID.randomUUID().toString(), "msisdn", "233241000001",
                "type", "start", "input", "", "extension", extension));
        String ts = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        int forged = api.http.post().uri("/v1/ussd/merchant-bills").header("Content-Type", "application/json")
                .header("X-Ussd-Timestamp", ts).header("X-Ussd-Nonce", nonce)
                .header("X-Ussd-Signature", UssdGateways.sign("some-other-secret", ts, nonce, body))
                .body(body).exchange((req, res) -> res.getStatusCode().value());
        assertThat(forged).isIn(401, 403);

        String session = UUID.randomUUID().toString();
        assertThat(step(api, session, "start", "", extension)).contains("bill code");
        assertThat(step(api, session, "continue", billCode, "")).contains("Kelewele Corner");
        step(api, session, "continue", "1", "");
        switches.setModuleEnabled(KillSwitchService.MOBILE_MONEY_COLLECTIONS, false, "USSD switch-off test", "test");
        assertThat(step(api, session, "continue", "1", "")).contains("No new charge");
        assertThat(attempts(ref)).isZero();
    }

    @Test
    void aGuestPaysTheirShareOfASplitTableBillByDirectDial() throws InterruptedException {
        switches.resetForTesting();
        var api = new TestApi(port);
        String suffix = UUID.randomUUID().toString();
        String owner = api.token("dial-split-" + suffix);
        var m = ok(api.call("POST", "/v1/merchants", owner, null, Map.of(
                "legalName", "Red Red House", "tradingName", "Red Red House", "kind", "merchant", "contactPhone", TestApi.uniquePhone())));
        String merchant = m.path("id").asString();
        String extension = m.path("merchantCode").asString();
        ok(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("dial-rev3-" + suffix, "ops"), null, Map.of("decision", "approve")));
        var order = ok(api.call("POST", "/v1/pos/orders", owner, suffix, Map.of("merchantId", merchant,
                "discountPesewas", 0, "taxPesewas", 0, "tipPesewas", 0, "orderType", "TAKEAWAY", "items", List.of(Map.of("itemName", "Red red", "quantity", 2,
                        "unitPricePesewas", 1_500, "discountPesewas", 0, "taxPesewas", 0)))));
        String orderPath = "/v1/pos/orders/" + order.path("id").asString();
        var plan = ok(api.call("POST", orderPath + "/splits/even?count=2", owner, null, null));
        String share = plan.path("subBills").get(0).path("splitKey").asString();
        assertThat(api.call("POST", orderPath + "/digital-checkout/ussd", owner, null, null).status())
                .as("a split bill needs a share").isEqualTo(400);

        var offered = ok(api.call("POST", orderPath + "/digital-checkout/ussd?splitKey=" + share, owner, null, null));
        assertThat(offered.path("amount").asLong()).isEqualTo(1_500);
        String billCode = offered.path("ussd").path("billCode").asString();
        assertThat(offered.path("ussd").path("directDial").asString()).isEqualTo("*999*" + extension + "*" + billCode + "#");
        // The bill stays payable for the Dial to pay window (two hours by default), longer than the till window.
        var until = java.time.OffsetDateTime.parse(offered.path("ussd").path("payableUntil").asString());
        assertThat(until).isAfter(java.time.OffsetDateTime.now().plusMinutes(100));
        assertThat(ok(api.call("POST", orderPath + "/digital-checkout/ussd?splitKey=" + share, owner, null, null))
                .path("ussd").path("billCode").asString()).isEqualTo(billCode);
        assertThat(api.call("POST", orderPath + "/items", owner, "add-" + suffix, Map.of("items", List.of(Map.of("itemName", "Plantain",
                "quantity", 1, "unitPricePesewas", 500, "discountPesewas", 0, "taxPesewas", 0)))).body().toString())
                .contains("Dial to pay");

        String session = UUID.randomUUID().toString();
        String review = step(api, session, "start", "", "*999*" + extension + "*" + billCode + "#");
        assertThat(review).contains("Red Red House", "GHS 15.00").contains("Choose mobile money network");
        var networks = ok(api.call("GET", "/v1/pos/tenders/available", owner, null, null)).path("momoNetworks");
        int mtn = 0;
        for (int i = 0; i < networks.size(); i++) if ("mtn".equals(networks.get(i).asString())) mtn = i + 1;
        step(api, session, "continue", Integer.toString(mtn), "");
        assertThat(step(api, session, "continue", "1", "")).contains("approval prompt");
        rails.recover(100, true);
        for (int i = 0; i < 50; i++) {
            if (ok(api.call("GET", orderPath, owner, null, null)).path("paidPesewas").asLong() == 1_500) break;
            Thread.sleep(100);
        }
        var after = ok(api.call("GET", orderPath, owner, null, null));
        assertThat(after.path("paidPesewas").asLong()).isEqualTo(1_500);
        assertThat(after.path("status").asString()).isEqualTo("PARTIAL");
        var shares = ok(api.call("GET", orderPath + "/splits", owner, null, null)).path("subBills");
        assertThat(shares.get(0).path("status").asString()).isEqualTo("PAID");
        assertThat(shares.get(1).path("paidPesewas").asLong()).isZero();
    }

    @Test
    void gatewayNonceScopingInvalidTypeKillSwitchAndCorruptSessionResilience() {
        switches.resetForTesting();
        var api = new TestApi(port);
        String suffix = UUID.randomUUID().toString();
        String owner = api.token("dial-edge-" + suffix);
        var m = ok(api.call("POST", "/v1/merchants", owner, null, Map.of(
                "legalName", "Kofi Edge Shop", "tradingName", "Kofi Edge Shop", "kind", "merchant", "contactPhone", TestApi.uniquePhone())));
        String merchant = m.path("id").asString();
        String extension = m.path("merchantCode").asString();
        ok(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("dial-edge-rev-" + suffix, "ops"), null, Map.of("decision", "approve")));
        var order = ok(api.call("POST", "/v1/pos/orders", owner, suffix, Map.of("merchantId", merchant,
                "discountPesewas", 0, "taxPesewas", 0, "tipPesewas", 0, "orderType", "TAKEAWAY", "items", List.of(Map.of("itemName", "Bofrot", "quantity", 1,
                        "unitPricePesewas", 500, "discountPesewas", 0, "taxPesewas", 0)))));
        var offered = ok(api.call("POST", "/v1/pos/orders/" + order.path("id").asString() + "/digital-checkout/ussd", owner, null, null));
        String billCode = offered.path("ussd").path("billCode").asString();

        // 1. Same nonce across generic and merchant-bills gateways must NOT collide.
        switches.setModuleEnabled("consumer-wallet", true, "enable wallet for cross-gateway nonce test", "test");
        String sharedNonce = "shared-" + suffix;
        String ts = Long.toString(Instant.now().getEpochSecond());
        String genericBody = json.writeValueAsString(Map.of("sessionId", "g-" + suffix, "msisdn", "233241000011",
                "type", "start", "input", ""));
        int genericStatus = api.http.post().uri("/v1/ussd/generic").header("Content-Type", "application/json")
                .header("X-Ussd-Timestamp", ts).header("X-Ussd-Nonce", sharedNonce)
                .header("X-Ussd-Signature", UssdGateways.sign("test-ussd-secret", ts, sharedNonce, genericBody))
                .body(genericBody).exchange((req, res) -> res.getStatusCode().value());
        assertThat(genericStatus).isEqualTo(200);
        String billsBody = json.writeValueAsString(Map.of("sessionId", "b-" + suffix, "msisdn", "233241000011",
                "type", "start", "input", "", "extension", extension));
        int billsStatus = api.http.post().uri("/v1/ussd/merchant-bills").header("Content-Type", "application/json")
                .header("X-Ussd-Timestamp", ts).header("X-Ussd-Nonce", sharedNonce)
                .header("X-Ussd-Signature", UssdGateways.sign("test-merchant-ussd-secret", ts, sharedNonce, billsBody))
                .body(billsBody).exchange((req, res) -> res.getStatusCode().value());
        assertThat(billsStatus).isEqualTo(200);

        // 2. Invalid USSD request type returns HTTP 400.
        String badNonce = "bad-" + suffix;
        String badTypeBody = json.writeValueAsString(Map.of("sessionId", "bad-" + suffix, "msisdn", "233241000011",
                "type", "bogus", "input", "", "extension", extension));
        var badTypeRes = api.http.post().uri("/v1/ussd/merchant-bills").header("Content-Type", "application/json")
                .header("X-Ussd-Timestamp", ts).header("X-Ussd-Nonce", badNonce)
                .header("X-Ussd-Signature", UssdGateways.sign("test-merchant-ussd-secret", ts, badNonce, badTypeBody))
                .body(badTypeBody).exchange((req, res) -> Map.entry(res.getStatusCode().value(), res.bodyTo(String.class)));
        assertThat(badTypeRes.getKey()).isEqualTo(400);
        assertThat(badTypeRes.getValue()).contains("invalid_ussd_type");

        // 3. Kill-switch off before dialing ends immediately on an open bill without listing networks.
        switches.setModuleEnabled(KillSwitchService.MOBILE_MONEY_COLLECTIONS, false, "pre-dial kill switch test", "test");
        String ksSession = "ks-" + suffix;
        assertThat(step(api, ksSession, "start", "", extension)).contains("bill code");
        assertThat(step(api, ksSession, "continue", billCode, "")).contains("currently unavailable");

        // 4. Corrupted/incomplete ussd_session rows return clean messages instead of HTTP 500.
        switches.resetForTesting();
        String missingOptionsSession = "corrupt-net-" + suffix;
        db.sql("""
                INSERT INTO ussd_session (session_id, msisdn, state, gateway, updated_at)
                VALUES (:id, '233241000000', CAST('{"step":"network"}' AS jsonb), 'merchant-bills', now())""")
                .param("id", "merchant-bills:" + missingOptionsSession).update();
        assertThat(step(api, missingOptionsSession, "continue", "1", ""))
                .contains("Choose mobile money network");

        String badAmountSession = "corrupt-amt-" + suffix;
        String badAmountState = json.writeValueAsString(Map.of(
                "step", "confirm",
                "extension", extension,
                "bill", billCode,
                "network", "mtn",
                "approved", "not-a-number"));
        db.sql("""
                INSERT INTO ussd_session (session_id, msisdn, state, gateway, updated_at)
                VALUES (:id, '233241000000', CAST(:state AS jsonb), 'merchant-bills', now())""")
                .param("id", "merchant-bills:" + badAmountSession)
                .param("state", badAmountState)
                .update();
        assertThat(step(api, badAmountSession, "continue", "1", ""))
                .isEqualTo("Session expired. Please dial again.");
    }

    private long attempts(String ref) {
        return db.sql("""
                SELECT count(*) FROM payment_attempt a JOIN checkout c ON c.id=a.checkout_id
                WHERE c.reference=:ref
                """).param("ref", ref).query(Long.class).single();
    }

    private String step(TestApi api, String session, String type, String input, String extension) {
        String body = json.writeValueAsString(Map.of("sessionId", session, "msisdn", "233241000000", "type", type,
                "input", input, "extension", extension));
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        return api.http.post().uri("/v1/ussd/merchant-bills").header("Content-Type", "application/json")
                .header("X-Ussd-Timestamp", timestamp).header("X-Ussd-Nonce", nonce)
                .header("X-Ussd-Signature", UssdGateways.sign("test-merchant-ussd-secret", timestamp, nonce, body))
                .body(body).retrieve().body(JsonNode.class).path("message").asString();
    }

    private static JsonNode ok(TestApi.Response response) {
        assertThat(response.status()).as(String.valueOf(response.body())).isEqualTo(200);
        return response.body();
    }
}
