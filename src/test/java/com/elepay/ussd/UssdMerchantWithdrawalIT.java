package com.elepay.ussd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.ApiException;
import com.elepay.common.CustodyMode;
import com.elepay.common.PaymentCustody;
import com.elepay.ledger.Ledger;
import com.elepay.payout.MerchantUssdChannel;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * End-to-end integration tests for Single-SIM bound Merchant USSD Earnings & Withdrawals:
 * strict single-SIM + owner binding, cooling-off on SIM re-bind, verified destination allowlist,
 * large-payout dual-control guard, replay safety, multi-store picker, and non-custodial handling.
 */
class UssdMerchantWithdrawalIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired JdbcClient db;
    @Autowired PaymentCustody paymentCustody;
    @Autowired MerchantUssdChannel merchantUssd;

    TestApi api;
    String suffix;
    String opsToken;
    String ownerSubject;
    String ownerToken;
    String ownerPhone;
    UUID ownerCustomerId;
    UUID merchantId;
    String merchantCode;
    final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        suffix = UUID.randomUUID().toString();
        opsToken = api.token("ops-mu-" + suffix, "ops");
        ownerSubject = "owner-mu-" + suffix;
        ownerToken = api.token(ownerSubject);
        ownerPhone = TestApi.uniquePhone();
        ownerCustomerId = api.enroll(opsToken, ownerSubject, ownerPhone, "Ama Merchant Owner");
        assertThat(api.call("PUT", "/v1/wallet/ussd-pin", ownerToken, null, Map.of("pin", "4826")).status())
                .isEqualTo(200);

        JsonNode created = api.call("POST", "/v1/merchants", ownerToken, null, Map.of(
                "legalName", "Ama Ventures Ltd",
                "tradingName", "Ama Groceries",
                "kind", "merchant",
                "contactPhone", ownerPhone
        )).body();
        merchantId = UUID.fromString(created.get("id").asString());
        merchantCode = created.get("merchantCode").asString();
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchantId + "/review", opsToken, null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
    }

    private JsonNode step(String msisdn, String session, String type, String input) {
        String body = json.writeValueAsString(Map.of(
                "sessionId", session, "msisdn", msisdn, "type", type, "input", input));
        String timestamp = String.valueOf(java.time.Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        return api.http.post().uri("/v1/ussd/generic")
                .header("Content-Type", "application/json")
                .header("X-Ussd-Timestamp", timestamp)
                .header("X-Ussd-Nonce", nonce)
                .header("X-Ussd-Signature", UssdGateways.sign("test-ussd-secret", timestamp, nonce, body))
                .body(body)
                .retrieve()
                .body(JsonNode.class);
    }

    private UUID addVerifiedMomoDestination(String phone, String name) {
        var res = api.call("POST", "/v1/merchants/" + merchantId + "/settlement-destinations", ownerToken, null,
                Map.of("type", "momo", "network", "mtn", "accountNumber", phone, "accountName", name));
        assertThat(res.status()).isEqualTo(200);
        assertThat(res.body().get("verification").asString()).isEqualTo("verified");
        return UUID.fromString(res.body().get("id").asString());
    }

    private void fundMerchant(UUID targetMerchant, String bucket, long pesewas) {
        ledger.post(Ledger.Posting.of("test-merchant-fund", UUID.randomUUID().toString(), "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), pesewas),
                Ledger.Leg.credit(Ledger.code("merchant", targetMerchant, bucket, "GHS"), pesewas))));
    }

    @Test
    void boundOwnerChecksEarningsWithdrawsToVerifiedDestinationChecksHistoryAndReplaysSafely() {
        // Onboarding bound ussd_withdrawal_phone to normalized contactPhone and active = true.
        var binding = api.call("GET", "/v1/merchants/" + merchantId + "/ussd-binding", ownerToken, null, null);
        assertThat(binding.status()).isEqualTo(200);
        assertThat(binding.body().get("ussdWithdrawalPhone").asString()).isEqualTo(ownerPhone);
        assertThat(binding.body().get("coolingOffUntil").isNull()).isTrue();
        assertThat(binding.body().get("active").asBoolean()).isTrue();
        assertThat(binding.body().get("coolingOffHours").asInt()).isGreaterThanOrEqualTo(24);

        String destPhone = "0241238915";
        addVerifiedMomoDestination(destPhone, "Ama Ventures Ltd");
        fundMerchant(merchantId, "available", 25_000L);
        fundMerchant(merchantId, "pending", 4_000L);

        // Record a real checkout payment today so Today's sales reflects business-day sales.
        String payerPhone = TestApi.uniquePhone();
        String payerSub = "payer-mu-" + suffix;
        UUID payerId = api.enroll(opsToken, payerSub, payerPhone, "Kwame Payer");
        assertThat(api.call("PUT", "/v1/wallet/ussd-pin", api.token(payerSub), null, Map.of("pin", "5937")).status())
                .isEqualTo(200);
        ledger.post(Ledger.Posting.of("test-payer-fund", UUID.randomUUID().toString(), "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 10_000L),
                Ledger.Leg.credit(Ledger.code("customer", payerId, "available", "GHS"), 10_000L))));
        String paySession = "pay-" + suffix;
        step(payerPhone, paySession, "start", "");
        step(payerPhone, paySession, "continue", "3");
        step(payerPhone, paySession, "continue", merchantCode);
        step(payerPhone, paySession, "continue", "15.00");
        assertThat(step(payerPhone, paySession, "continue", "5937").get("message").asString())
                .startsWith("Paid GHS 15.00 to Ama Groceries");

        // 1. Bound owner SIM sees 4. My Business and checks earnings with PIN.
        String s1 = "earn-" + suffix;
        assertThat(step(ownerPhone, s1, "start", "").get("message").asString()).isEqualTo(UssdMenu.ROOT_MERCHANT);
        assertThat(step(ownerPhone, s1, "continue", "4").get("message").asString())
                .contains("Ama Groceries")
                .contains("1. Earnings & balance")
                .contains("2. Withdraw funds")
                .contains("3. Last 3 withdrawals");
        assertThat(step(ownerPhone, s1, "continue", "1").get("message").asString()).isEqualTo("Enter PIN");
        JsonNode earnings = step(ownerPhone, s1, "continue", "4826");
        assertThat(earnings.get("end").asBoolean()).isTrue();
        assertThat(earnings.get("message").asString())
                .contains("Ama Groceries")
                .contains("Available: GHS 250.00")
                .contains("Pending: GHS 55.00")
                .contains("Today's sales: GHS 15.00 (1)");

        // 2. Last 3 withdrawals before any withdrawal says none yet.
        String s2 = "hist0-" + suffix;
        step(ownerPhone, s2, "start", "");
        step(ownerPhone, s2, "continue", "4");
        step(ownerPhone, s2, "continue", "3");
        JsonNode noHistory = step(ownerPhone, s2, "continue", "4826");
        assertThat(noHistory.get("end").asBoolean()).isTrue();
        assertThat(noHistory.get("message").asString()).isEqualTo("No withdrawals yet.");

        // 3. Pre-PIN protection: Option 2 asks for PIN first; wrong PIN discloses neither destinations nor balance.
        String wrongPinSid = "wd-wrong-pin-" + suffix;
        step(ownerPhone, wrongPinSid, "start", "");
        step(ownerPhone, wrongPinSid, "continue", "4");
        JsonNode pinPrompt = step(ownerPhone, wrongPinSid, "continue", "2");
        assertThat(pinPrompt.get("end").asBoolean()).isFalse();
        assertThat(pinPrompt.get("message").asString()).isEqualTo("Enter PIN");
        JsonNode denied = step(ownerPhone, wrongPinSid, "continue", "0000");
        assertThat(denied.get("end").asBoolean()).isTrue();
        assertThat(denied.get("message").asString())
                .startsWith("Wrong PIN")
                .doesNotContain("MTN")
                .doesNotContain("024***8915")
                .doesNotContain("250.00");

        // 4. Withdraw GHS 50.00 to verified mobile money destination with upfront PIN, invalid-amount retry & confirm.
        String wdSession = "wd-" + suffix;
        step(ownerPhone, wdSession, "start", "");
        step(ownerPhone, wdSession, "continue", "4");
        assertThat(step(ownerPhone, wdSession, "continue", "2").get("message").asString()).isEqualTo("Enter PIN");
        JsonNode destList = step(ownerPhone, wdSession, "continue", "4826");
        assertThat(destList.get("end").asBoolean()).isFalse();
        assertThat(destList.get("message").asString()).contains("MTN 024***8915");
        JsonNode askAmt = step(ownerPhone, wdSession, "continue", "1");
        assertThat(askAmt.get("message").asString()).contains("Available: GHS 250.00");
        JsonNode retryAmt = step(ownerPhone, wdSession, "continue", "0");
        assertThat(retryAmt.get("end").asBoolean()).isFalse();
        assertThat(retryAmt.get("message").asString()).contains("Invalid amount");
        JsonNode confirm = step(ownerPhone, wdSession, "continue", "50.00");
        assertThat(confirm.get("end").asBoolean()).isFalse();
        assertThat(confirm.get("message").asString())
                .contains("Withdraw GHS 50.00")
                .contains("MTN 024***8915")
                .contains("Fee GHS 0.00")
                .contains("1. Confirm")
                .contains("0. Cancel");
        JsonNode invalidConfirm = step(ownerPhone, wdSession, "continue", "9");
        assertThat(invalidConfirm.get("end").asBoolean()).isFalse();
        assertThat(invalidConfirm.get("message").asString()).contains("Invalid choice").contains("1. Confirm");
        JsonNode done = step(ownerPhone, wdSession, "continue", "1");
        assertThat(done.get("end").asBoolean()).isTrue();
        assertThat(done.get("message").asString())
                .contains("Withdrew GHS 50.00 to MTN 024***8915")
                .contains("Ref PO");

        assertThat(ledger.balance(Ledger.code("merchant", merchantId, "available", "GHS"))).isEqualTo(20_000L);
        long auditCount = db.sql("SELECT count(*) FROM audit_log WHERE action = 'merchant.ussd_withdrawal' AND subject = :t")
                .param("t", "merchant:" + merchantId).query(Long.class).single();
        assertThat(auditCount).isEqualTo(1L);

        // 5. Duplicate session replay with the same sessionId must NOT double-withdraw.
        step(ownerPhone, wdSession, "start", "");
        step(ownerPhone, wdSession, "continue", "4");
        step(ownerPhone, wdSession, "continue", "2");
        step(ownerPhone, wdSession, "continue", "4826");
        step(ownerPhone, wdSession, "continue", "1");
        step(ownerPhone, wdSession, "continue", "50.00");
        JsonNode replayed = step(ownerPhone, wdSession, "continue", "1");
        assertThat(replayed.get("end").asBoolean()).isTrue();
        assertThat(replayed.get("message").asString()).isEqualTo(done.get("message").asString());
        assertThat(ledger.balance(Ledger.code("merchant", merchantId, "available", "GHS"))).isEqualTo(20_000L);
        long payoutRows = db.sql("SELECT count(*) FROM payout WHERE owner_type = 'merchant' AND owner_id = :m")
                .param("m", merchantId).query(Long.class).single();
        assertThat(payoutRows).isEqualTo(1L);

        // 6. Last 3 withdrawals now lists the completed withdrawal with masked destination.
        String s3 = "hist1-" + suffix;
        step(ownerPhone, s3, "start", "");
        step(ownerPhone, s3, "continue", "4");
        step(ownerPhone, s3, "continue", "3");
        JsonNode history = step(ownerPhone, s3, "continue", "4826");
        assertThat(history.get("end").asBoolean()).isTrue();
        assertThat(history.get("message").asString())
                .contains("Last withdrawals:")
                .contains("GHS 50.00 MTN 024***8915");
    }

    @Test
    void unboundSimsAndNonOwnerMembersSeeZeroLeakageAndCannotAccessMyBusiness() {
        // Add finance, admin, and cashier members + unrelated customer.
        UUID branchId = UUID.fromString(api.call("POST", "/v1/merchants/" + merchantId + "/branches", ownerToken, null,
                Map.of("name", "Main Branch")).body().get("id").asString());
        String financeSub = "fin-mu-" + suffix;
        String adminSub = "adm-mu-" + suffix;
        String cashierSub = "cash-mu-" + suffix;
        String outsiderSub = "out-mu-" + suffix;

        assertThat(api.call("PUT", "/v1/merchants/" + merchantId + "/members/" + financeSub, ownerToken, null,
                Map.of("role", "finance")).status()).isEqualTo(200);
        assertThat(api.call("PUT", "/v1/merchants/" + merchantId + "/members/" + adminSub, ownerToken, null,
                Map.of("role", "admin")).status()).isEqualTo(200);
        assertThat(api.call("PUT", "/v1/merchants/" + merchantId + "/members/" + cashierSub, ownerToken, null,
                Map.of("role", "cashier", "branchId", branchId.toString())).status()).isEqualTo(200);

        String financePhone = TestApi.uniquePhone();
        String adminPhone = TestApi.uniquePhone();
        String cashierPhone = TestApi.uniquePhone();
        String outsiderPhone = TestApi.uniquePhone();
        for (var entry : List.of(
                Map.entry(financeSub, financePhone),
                Map.entry(adminSub, adminPhone),
                Map.entry(cashierSub, cashierPhone),
                Map.entry(outsiderSub, outsiderPhone))) {
            api.enroll(opsToken, entry.getKey(), entry.getValue(), "User " + entry.getKey());
            assertThat(api.call("PUT", "/v1/wallet/ussd-pin", api.token(entry.getKey()), null,
                    Map.of("pin", "6172")).status()).isEqualTo(200);
        }

        // None of them see 4. My Business and typing 4 returns "Invalid choice\n" + ROOT.
        for (String phone : List.of(financePhone, adminPhone, cashierPhone, outsiderPhone)) {
            String sid = "unauth-" + UUID.randomUUID();
            assertThat(step(phone, sid, "start", "").get("message").asString()).isEqualTo(UssdMenu.ROOT);
            JsonNode tried4 = step(phone, sid, "continue", "4");
            assertThat(tried4.get("end").asBoolean()).isFalse();
            assertThat(tried4.get("message").asString()).isEqualTo("Invalid choice\n" + UssdMenu.ROOT);
        }

        // Even if the merchant's ussd_withdrawal_phone happens to match a finance member's SIM,
        // non-owner role is strictly rejected.
        db.sql("UPDATE merchant SET ussd_withdrawal_phone = :p WHERE id = :id")
                .param("p", financePhone).param("id", merchantId).update();
        String finSid = "fin-same-sim-" + suffix;
        assertThat(step(financePhone, finSid, "start", "").get("message").asString()).isEqualTo(UssdMenu.ROOT);
        assertThat(step(financePhone, finSid, "continue", "4").get("message").asString())
                .isEqualTo("Invalid choice\n" + UssdMenu.ROOT);
    }

    @Test
    void rebindingRequiresOwnerEnforcesCoolingOffAndImmediatelyRevokesOldSim() {
        UUID branchId = UUID.fromString(api.call("POST", "/v1/merchants/" + merchantId + "/branches", ownerToken, null,
                Map.of("name", "Branch A")).body().get("id").asString());
        String financeSub = "fin-rb-" + suffix;
        String adminSub = "adm-rb-" + suffix;
        String cashierSub = "cash-rb-" + suffix;
        api.call("PUT", "/v1/merchants/" + merchantId + "/members/" + financeSub, ownerToken, null, Map.of("role", "finance"));
        api.call("PUT", "/v1/merchants/" + merchantId + "/members/" + adminSub, ownerToken, null, Map.of("role", "admin"));
        api.call("PUT", "/v1/merchants/" + merchantId + "/members/" + cashierSub, ownerToken, null,
                Map.of("role", "cashier", "branchId", branchId.toString()));

        // Create a merchant API key to confirm API keys cannot re-bind USSD SIM.
        var keyCall = api.call("POST", "/v1/merchants/" + merchantId + "/api-keys", ownerToken, null,
                Map.of("label", "ops-key", "scopes", List.of("view", "collect")));
        assertThat(keyCall.status()).as(keyCall.body().toString()).isEqualTo(200);
        String rawApiKey = keyCall.body().get("secret").asString();

        String newPhone = TestApi.uniquePhone();

        // GET /ussd-binding: allowed for owner, admin, finance; forbidden for cashier.
        assertThat(api.call("GET", "/v1/merchants/" + merchantId + "/ussd-binding", api.token(adminSub), null, null).status())
                .isEqualTo(200);
        assertThat(api.call("GET", "/v1/merchants/" + merchantId + "/ussd-binding", api.token(financeSub), null, null).status())
                .isEqualTo(200);
        assertThat(api.call("GET", "/v1/merchants/" + merchantId + "/ussd-binding", api.token(cashierSub), null, null).status())
                .isEqualTo(403);

        // PUT /ussd-binding: rejected for admin, finance, cashier, and api_key.
        assertThat(api.call("PUT", "/v1/merchants/" + merchantId + "/ussd-binding", api.token(adminSub), null,
                Map.of("phone", newPhone)).status()).isEqualTo(403);
        assertThat(api.call("PUT", "/v1/merchants/" + merchantId + "/ussd-binding", api.token(financeSub), null,
                Map.of("phone", newPhone)).status()).isEqualTo(403);
        assertThat(api.call("PUT", "/v1/merchants/" + merchantId + "/ussd-binding", api.token(cashierSub), null,
                Map.of("phone", newPhone)).status()).isEqualTo(403);
        int apiKeyStatus = api.http.put().uri("/v1/merchants/" + merchantId + "/ussd-binding")
                .header("X-Elepay-Api-Key", rawApiKey)
                .header("Content-Type", "application/json")
                .body(Map.of("phone", newPhone))
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(apiKeyStatus).isEqualTo(403);

        // Owner re-binds to newPhone -> 24h cooling-off active = false, audit logged.
        UUID destId = addVerifiedMomoDestination("0249991122", "Ama Ventures Ltd");
        fundMerchant(merchantId, "available", 10_000L);

        var updated = api.call("PUT", "/v1/merchants/" + merchantId + "/ussd-binding", ownerToken, null,
                Map.of("phone", "0" + newPhone.substring(3)));
        assertThat(updated.status()).isEqualTo(200);
        assertThat(updated.body().get("ussdWithdrawalPhone").asString()).isEqualTo(newPhone);
        assertThat(updated.body().get("coolingOffUntil").isNull()).isFalse();
        assertThat(updated.body().get("active").asBoolean()).isFalse();
        assertThat(updated.body().get("coolingOffHours").asInt()).isGreaterThanOrEqualTo(24);

        long auditChanged = db.sql("SELECT count(*) FROM audit_log WHERE action = 'merchant.ussd_withdrawal_phone_changed' AND subject = :t")
                .param("t", "merchant:" + merchantId).query(Long.class).single();
        assertThat(auditChanged).isEqualTo(1L);

        // Old SIM immediately loses 4. My Business.
        String oldSid = "old-sim-" + suffix;
        assertThat(step(ownerPhone, oldSid, "start", "").get("message").asString()).isEqualTo(UssdMenu.ROOT);
        assertThat(step(ownerPhone, oldSid, "continue", "4").get("message").asString())
                .isEqualTo("Invalid choice\n" + UssdMenu.ROOT);

        // Owner moves wallet to newPhone: sees 4. My Business, but Option 2 is locked by cooling-off.
        db.sql("UPDATE customer SET phone = :p WHERE id = :id").param("p", newPhone).param("id", ownerCustomerId).update();
        String newSid = "new-sim-cool-" + suffix;
        assertThat(step(newPhone, newSid, "start", "").get("message").asString()).isEqualTo(UssdMenu.ROOT_MERCHANT);
        step(newPhone, newSid, "continue", "4");
        JsonNode blocked = step(newPhone, newSid, "continue", "2");
        assertThat(blocked.get("end").asBoolean()).isTrue();
        assertThat(blocked.get("message").asString()).containsIgnoringCase("cooling-off");

        // Direct channel withdraw also rejects during cooling-off.
        assertThatThrownBy(() -> merchantUssd.withdraw(merchantId, ownerSubject, newPhone, destId, 1_000L, "cool-key-" + suffix))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("cooling-off");
    }

    @Test
    void unverifiedOrCoolingOffDestinationAndLargePayoutAreBlockedViaUssd() {
        UUID destId = addVerifiedMomoDestination("0245556677", "Ama Ventures Ltd");
        fundMerchant(merchantId, "available", 6_000_000L);

        // Mark destination as in 24h cooling-off -> USSD Option 2 reports no verified account ready after PIN.
        db.sql("UPDATE settlement_destination SET cooling_off_until = now() + interval '24 hours' WHERE id = :id")
                .param("id", destId).update();
        String coolDestSid = "cool-dest-" + suffix;
        step(ownerPhone, coolDestSid, "start", "");
        step(ownerPhone, coolDestSid, "continue", "4");
        assertThat(step(ownerPhone, coolDestSid, "continue", "2").get("message").asString()).isEqualTo("Enter PIN");
        JsonNode noneReady = step(ownerPhone, coolDestSid, "continue", "4826");
        assertThat(noneReady.get("end").asBoolean()).isTrue();
        assertThat(noneReady.get("message").asString())
                .isEqualTo("No verified settlement account ready. Add and verify one in ELEPAY first.");
        assertThatThrownBy(() -> merchantUssd.withdraw(merchantId, ownerSubject, ownerPhone, destId, 1_000L, "cool-dest-key-" + suffix))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("cooling-off");

        // Also verify unverified destination is excluded and rejected.
        db.sql("UPDATE settlement_destination SET cooling_off_until = NULL, verification = 'unverified' WHERE id = :id")
                .param("id", destId).update();
        String unverifiedSid = "unver-dest-" + suffix;
        step(ownerPhone, unverifiedSid, "start", "");
        step(ownerPhone, unverifiedSid, "continue", "4");
        assertThat(step(ownerPhone, unverifiedSid, "continue", "2").get("message").asString()).isEqualTo("Enter PIN");
        assertThat(step(ownerPhone, unverifiedSid, "continue", "4826").get("message").asString())
                .isEqualTo("No verified settlement account ready. Add and verify one in ELEPAY first.");
        assertThatThrownBy(() -> merchantUssd.withdraw(merchantId, ownerSubject, ownerPhone, destId, 1_000L, "unver-key-" + suffix))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("verified");

        // Restore verified destination; attempt withdrawal >= largePayoutPesewas (default GHS 50,000 = 5,000,000 pesewas).
        db.sql("UPDATE settlement_destination SET verification = 'verified' WHERE id = :id")
                .param("id", destId).update();
        String largeSid = "large-" + suffix;
        step(ownerPhone, largeSid, "start", "");
        step(ownerPhone, largeSid, "continue", "4");
        step(ownerPhone, largeSid, "continue", "2");
        step(ownerPhone, largeSid, "continue", "4826");
        step(ownerPhone, largeSid, "continue", "1");
        JsonNode largeRejected = step(ownerPhone, largeSid, "continue", "50000");
        assertThat(largeRejected.get("end").asBoolean()).isTrue();
        assertThat(largeRejected.get("message").asString()).containsIgnoringCase("approval");
        assertThatThrownBy(() -> merchantUssd.withdraw(merchantId, ownerSubject, ownerPhone, destId, 5_000_000L, "large-key-" + suffix))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("approval");

        // Sub-threshold splitting (smurfing): two GHS 30,000 withdrawals each pass the single-tx check
        // (< GHS 50,000), but the second must be blocked by the rolling 24-hour cumulative USSD cap.
        fundMerchant(merchantId, "available", 7_000_000L);
        var firstSplit = merchantUssd.withdraw(merchantId, ownerSubject, ownerPhone, destId, 3_000_000L, "split-1-" + suffix);
        assertThat(firstSplit.amountPesewas()).isEqualTo(3_000_000L);
        assertThatThrownBy(() -> merchantUssd.withdraw(merchantId, ownerSubject, ownerPhone, destId, 3_000_000L, "split-2-" + suffix))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("ussd_daily_limit_exceeded"));
        String splitSid = "split-menu-" + suffix;
        step(ownerPhone, splitSid, "start", "");
        step(ownerPhone, splitSid, "continue", "4");
        step(ownerPhone, splitSid, "continue", "2");
        step(ownerPhone, splitSid, "continue", "4826");
        step(ownerPhone, splitSid, "continue", "1");
        JsonNode splitBlocked = step(ownerPhone, splitSid, "continue", "30000");
        assertThat(splitBlocked.get("end").asBoolean()).isTrue();
        assertThat(splitBlocked.get("message").asString()).containsIgnoringCase("Daily USSD withdrawal limit");
    }

    @Test
    void nonCustodialMerchantSeesTodayPosSalesAndCleanWithdrawalNotice() {
        paymentCustody.setMerchantMode(merchantId, CustodyMode.NON_CUSTODIAL, "Test non-custodial store", "ops-test");
        UUID orderId = UUID.randomUUID();
        db.sql("""
                INSERT INTO pos_order (id, order_number, merchant_id, subtotal_pesewas, total_pesewas, paid_pesewas, status)
                VALUES (:id, :num, :m, 8500, 8500, 8500, 'PAID')""")
                .param("id", orderId)
                .param("num", "ORD-" + suffix.substring(0, 8))
                .param("m", merchantId)
                .update();
        db.sql("""
                INSERT INTO pos_tender_payment (id, order_id, merchant_id, tender_type, amount_pesewas, status, created_at)
                VALUES (:id, :o, :m, 'CASH', 8500, 'SUCCESS', now())""")
                .param("id", UUID.randomUUID())
                .param("o", orderId)
                .param("m", merchantId)
                .update();

        try {
            // Option 1: shows Today's sales + non-custodial notice.
            String s1 = "nc-earn-" + suffix;
            step(ownerPhone, s1, "start", "");
            step(ownerPhone, s1, "continue", "4");
            step(ownerPhone, s1, "continue", "1");
            JsonNode ncEarnings = step(ownerPhone, s1, "continue", "4826");
            assertThat(ncEarnings.get("end").asBoolean()).isTrue();
            assertThat(ncEarnings.get("message").asString())
                    .contains("Today's sales: GHS 85.00 (1)")
                    .contains(MerchantUssdChannel.NON_CUSTODIAL_NOTICE);

            // Option 2: returns clean non-custodial message.
            String s2 = "nc-wd-" + suffix;
            step(ownerPhone, s2, "start", "");
            step(ownerPhone, s2, "continue", "4");
            JsonNode ncWd = step(ownerPhone, s2, "continue", "2");
            assertThat(ncWd.get("end").asBoolean()).isTrue();
            assertThat(ncWd.get("message").asString()).isEqualTo(MerchantUssdChannel.NON_CUSTODIAL_NOTICE);
        } finally {
            db.sql("DELETE FROM pos_tender_payment WHERE order_id = :o").param("o", orderId).update();
            db.sql("DELETE FROM pos_order WHERE id = :o").param("o", orderId).update();
        }
    }

    @Test
    void refundAdjustedTodaySalesSnapshotRefreshAndMidSessionRevocation() {
        // 1. Checkout payment of GHS 20.00 with GHS 5.00 refunded -> net GHS 15.00 (1).
        UUID checkoutId = UUID.randomUUID();
        UUID posOrder1 = UUID.randomUUID();
        UUID posOrder2 = UUID.randomUUID();
        try {
            db.sql("""
                    INSERT INTO checkout (id, reference, collector_id, currency, subtotal, status, paid_at, expires_at, created_by)
                    VALUES (:id, :ref, :m, 'GHS', 2000, 'paid', now(), now() + interval '1 hour', :by)""")
                    .param("id", checkoutId)
                    .param("ref", "CK-" + suffix.substring(0, 8))
                    .param("m", merchantId)
                    .param("by", ownerSubject)
                    .update();
            db.sql("""
                    INSERT INTO checkout_allocation (checkout_id, line, merchant_id, kind, description, amount, merchant_fee, refunded)
                    VALUES (:c, 1, :m, 'sale', 'Refund test item', 2000, 0, 500)""")
                    .param("c", checkoutId)
                    .param("m", merchantId)
                    .update();

            // 2. POS payment of GHS 40.00 (SUCCESS) + GHS 30.00 (REFUNDED today) -> net POS GHS 40.00, total GHS 55.00 (2).
            db.sql("""
                    INSERT INTO pos_order (id, order_number, merchant_id, subtotal_pesewas, total_pesewas, paid_pesewas, status)
                    VALUES (:id, :num, :m, 4000, 4000, 4000, 'PAID')""")
                    .param("id", posOrder1).param("num", "POS1-" + suffix.substring(0, 6)).param("m", merchantId).update();
            db.sql("""
                    INSERT INTO pos_order (id, order_number, merchant_id, subtotal_pesewas, total_pesewas, paid_pesewas, status)
                    VALUES (:id, :num, :m, 3000, 3000, 0, 'VOIDED')""")
                    .param("id", posOrder2).param("num", "POS2-" + suffix.substring(0, 6)).param("m", merchantId).update();
            db.sql("""
                    INSERT INTO pos_tender_payment (id, order_id, merchant_id, tender_type, amount_pesewas, status, created_at)
                    VALUES (:id, :o, :m, 'CASH', 4000, 'SUCCESS', now())""")
                    .param("id", UUID.randomUUID()).param("o", posOrder1).param("m", merchantId).update();
            db.sql("""
                    INSERT INTO pos_tender_payment (id, order_id, merchant_id, tender_type, amount_pesewas, status, created_at, refunded_at)
                    VALUES (:id, :o, :m, 'CASH', 3000, 'REFUNDED', now(), now())""")
                    .param("id", UUID.randomUUID()).param("o", posOrder2).param("m", merchantId).update();

            var summary = merchantUssd.earningsSummary(merchantId, ownerSubject, ownerPhone);
            assertThat(summary.todaySalesPesewas()).isEqualTo(5_500L);
            assertThat(summary.todaySalesCount()).isEqualTo(2);
        } finally {
            db.sql("DELETE FROM checkout_allocation WHERE checkout_id = :c").param("c", checkoutId).update();
            db.sql("DELETE FROM checkout WHERE id = :c").param("c", checkoutId).update();
            db.sql("DELETE FROM pos_tender_payment WHERE order_id IN (:o1, :o2)")
                    .param("o1", posOrder1).param("o2", posOrder2).update();
            db.sql("DELETE FROM pos_order WHERE id IN (:o1, :o2)")
                    .param("o1", posOrder1).param("o2", posOrder2).update();
        }

        // 3. Invalid choice in biz_wd_dest refreshes destIds when a second verified destination is added mid-session.
        addVerifiedMomoDestination("0241112233", "Ama Ventures Ltd");
        fundMerchant(merchantId, "available", 10_000L);
        String destRaceSid = "dest-race-" + suffix;
        step(ownerPhone, destRaceSid, "start", "");
        step(ownerPhone, destRaceSid, "continue", "4");
        step(ownerPhone, destRaceSid, "continue", "2");
        assertThat(step(ownerPhone, destRaceSid, "continue", "4826").get("message").asString())
                .contains("024***2233")
                .doesNotContain("024***4455");
        addVerifiedMomoDestination("0243334455", "Ama Ventures Ltd");
        JsonNode refreshed = step(ownerPhone, destRaceSid, "continue", "9");
        assertThat(refreshed.get("end").asBoolean()).isFalse();
        assertThat(refreshed.get("message").asString())
                .contains("Invalid choice")
                .contains("024***2233")
                .contains("024***4455");
        // Choosing 2 now succeeds (destIds was refreshed on invalid choice).
        JsonNode pickedSecond = step(ownerPhone, destRaceSid, "continue", "2");
        assertThat(pickedSecond.get("end").asBoolean()).isFalse();
        assertThat(pickedSecond.get("message").asString()).contains("Available: GHS 100.00");

        // 4. Mid-session SIM revocation immediately ends biz_menu even on invalid input (no stale trading name echoed).
        String revokeSid = "revoke-mid-" + suffix;
        step(ownerPhone, revokeSid, "start", "");
        step(ownerPhone, revokeSid, "continue", "4");
        db.sql("UPDATE merchant SET ussd_withdrawal_phone = :p WHERE id = :id")
                .param("p", TestApi.uniquePhone()).param("id", merchantId).update();
        JsonNode revokedResp = step(ownerPhone, revokeSid, "continue", "9");
        assertThat(revokedResp.get("end").asBoolean()).isTrue();
        assertThat(revokedResp.get("message").asString())
                .isEqualTo("This phone is not authorized for this business.")
                .doesNotContain("Ama Groceries");
    }

    @Test
    void midSessionSimRevocationTerminatesEveryWithdrawalStep() {
        addVerifiedMomoDestination("0246661234", "Ama Ventures Ltd");
        fundMerchant(merchantId, "available", 10_000L);

        // Revoke SIM while sitting on biz_wd_dest -> pressing 0 (Back) must terminate immediately without echoing name.
        String destSid = "rev-dest-" + suffix;
        step(ownerPhone, destSid, "start", "");
        step(ownerPhone, destSid, "continue", "4");
        step(ownerPhone, destSid, "continue", "2");
        assertThat(step(ownerPhone, destSid, "continue", "4826").get("message").asString()).contains("024***1234");
        String newPhone1 = TestApi.uniquePhone();
        db.sql("UPDATE merchant SET ussd_withdrawal_phone = :p WHERE id = :id")
                .param("p", newPhone1).param("id", merchantId).update();
        JsonNode destRevoked = step(ownerPhone, destSid, "continue", "0");
        assertThat(destRevoked.get("end").asBoolean()).isTrue();
        assertThat(destRevoked.get("message").asString())
                .isEqualTo("This phone is not authorized for this business.")
                .doesNotContain("Ama Groceries");

        // Restore binding, advance to biz_wd_confirm, revoke SIM -> invalid input "9" must terminate without echoing amount/destination.
        db.sql("UPDATE merchant SET ussd_withdrawal_phone = :p WHERE id = :id")
                .param("p", ownerPhone).param("id", merchantId).update();
        String confirmSid = "rev-confirm-" + suffix;
        step(ownerPhone, confirmSid, "start", "");
        step(ownerPhone, confirmSid, "continue", "4");
        step(ownerPhone, confirmSid, "continue", "2");
        step(ownerPhone, confirmSid, "continue", "4826");
        step(ownerPhone, confirmSid, "continue", "1");
        assertThat(step(ownerPhone, confirmSid, "continue", "25.00").get("message").asString())
                .contains("Withdraw GHS 25.00")
                .contains("1. Confirm");
        db.sql("UPDATE merchant SET ussd_withdrawal_phone = :p WHERE id = :id")
                .param("p", TestApi.uniquePhone()).param("id", merchantId).update();
        JsonNode confirmRevoked = step(ownerPhone, confirmSid, "continue", "9");
        assertThat(confirmRevoked.get("end").asBoolean()).isTrue();
        assertThat(confirmRevoked.get("message").asString())
                .isEqualTo("This phone is not authorized for this business.")
                .doesNotContain("25.00")
                .doesNotContain("024***1234");
    }

    @Test
    void multiStoreOwnerGetsStorePickerAndCanSelectSecondStore() {
        JsonNode second = api.call("POST", "/v1/merchants", ownerToken, null, Map.of(
                "legalName", "Ama Bakery Ltd",
                "tradingName", "Ama Bakery",
                "kind", "merchant",
                "contactPhone", ownerPhone
        )).body();
        UUID secondId = UUID.fromString(second.get("id").asString());
        assertThat(api.call("POST", "/v1/ops/merchants/" + secondId + "/review", opsToken, null,
                Map.of("decision", "approve")).status()).isEqualTo(200);

        String sid = "multi-" + suffix;
        step(ownerPhone, sid, "start", "");
        JsonNode picker = step(ownerPhone, sid, "continue", "4");
        assertThat(picker.get("end").asBoolean()).isFalse();
        assertThat(picker.get("message").asString())
                .contains("1. Ama Groceries")
                .contains("2. Ama Bakery")
                .contains("0. Back");
        JsonNode invalidPick = step(ownerPhone, sid, "continue", "9");
        assertThat(invalidPick.get("end").asBoolean()).isFalse();
        assertThat(invalidPick.get("message").asString()).contains("Invalid choice").contains("2. Ama Bakery");
        JsonNode store2Menu = step(ownerPhone, sid, "continue", "2");
        assertThat(store2Menu.get("end").asBoolean()).isFalse();
        assertThat(store2Menu.get("message").asString()).startsWith("Ama Bakery\n1. Earnings & balance");
    }
}
