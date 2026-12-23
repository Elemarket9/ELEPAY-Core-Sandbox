package com.elepay.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.ledger.Ledger;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A chargeback that arrives after the merchant has already withdrawn the money. The network has taken the money
 * either way, so the dispute is always recorded; what the merchant's balance cannot cover is owed and repaid
 * before the merchant can pay out again.
 */
class ChargebackAfterPayoutIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired JdbcClient db;

    TestApi api;
    String s, ops, owner, customerToken;
    UUID merchant;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        ops = api.token("ops-" + s, "ops");
        owner = api.token("owner-" + s);
        merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Chargeback Co " + s,
                "tradingName", "Chargeback Co " + s, "kind", "merchant", "contactPhone", "0241234567"))
                .body().get("id").asString());
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 24));
        db.sql("""
                INSERT INTO settlement_destination
                    (id, owner_type, owner_id, type, network, account_number, account_name, verification, verified_name,
                     status, created_by, cooling_off_until)
                VALUES (:id, 'merchant', :m, 'momo', 'mtn', '233245550005', 'Owner Payout', 'verified', 'Owner Payout',
                        'active', 'test', now() - interval '1 hour')""")
                .param("id", UUID.randomUUID()).param("m", merchant).update();
        String subject = "customer-" + s;
        customerToken = api.token(subject);
        api.enroll(ops, subject, TestApi.uniquePhone(), "Kofi Boateng");
        api.call("POST", "/v1/wallet/topups", customerToken, "fund-" + s,
                Map.of("amount", 50_000, "method", "momo", "phone", "0245550005", "network", "mtn"));
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
    }

    long bal(String bucket) { return ledger.balance(Ledger.code("merchant", merchant, bucket, "GHS")); }

    /** A paid and settled sale: the money is in the merchant's available balance. */
    String settledSale(long amount) {
        var created = api.call("POST", "/v1/merchants/" + merchant + "/checkouts", owner, UUID.randomUUID().toString(),
                Map.of("amount", amount, "description", "Order " + amount));
        assertThat(created.status()).as(String.valueOf(created.body())).isEqualTo(200);
        String ref = created.body().get("reference").asString();
        var paid = api.call("POST", "/v1/checkouts/" + ref + "/pay/wallet", customerToken, UUID.randomUUID().toString(), null);
        assertThat(paid.status()).as(String.valueOf(paid.body())).isEqualTo(200);
        api.call("POST", "/v1/ops/settlements/run", ops, null, Map.of("ignoreDelay", true, "merchantId", merchant));
        return ref;
    }

    TestApi.Response payout(long amount) {
        return api.call("POST", "/v1/merchants/" + merchant + "/payout-batches", owner, UUID.randomUUID().toString(),
                Map.of("description", "Payout " + amount, "items", List.of(Map.of("reference", "PO-" + UUID.randomUUID(),
                        "amount", amount, "type", "momo", "network", "mtn", "accountNumber", "0245550005",
                        "accountName", "Owner Payout"))));
    }

    TestApi.Response dispute(String ref, long amount) {
        return api.call("POST", "/v1/ops/disputes", ops, null,
                Map.of("checkout", ref, "line", 0, "amount", amount, "reason", "Card holder says not received"));
    }

    @Test
    void aChargebackAfterTheMerchantWithdrewIsRecordedOwedAndRecoveredBeforeTheNextPayout() {
        String ref = settledSale(10_000);
        assertThat(bal("available")).isEqualTo(10_000);
        assertThat(payout(10_000).status()).isEqualTo(200);
        assertThat(bal("available")).isZero();

        var opened = dispute(ref, 10_000);
        assertThat(opened.status()).as("the chargeback is recorded although the money was paid out: " + opened.body())
                .isEqualTo(200);
        assertThat(opened.body().get("uncoveredAmount").asLong()).isEqualTo(10_000);
        assertThat(bal(Ledger.CHARGEBACK_DEBT)).isEqualTo(-10_000);
        assertThat(bal("reserved")).as("the held money covers the dispute plus the payout in flight").isGreaterThanOrEqualTo(10_000);
        assertThat(db.sql("SELECT count(*) FROM ops_item WHERE kind = 'dispute_owed_by_merchant' AND subject = :s")
                .param("s", "checkout:" + ref + ":0").query(Long.class).single()).isEqualTo(1);

        // The customer wins: the money goes back to the customer and the merchant still owes it.
        String id = opened.body().get("id").asString();
        assertThat(api.call("POST", "/v1/ops/disputes/" + id + "/resolve", ops, null,
                Map.of("outcome", "customer_won", "note", "Not delivered")).status()).isEqualTo(200);
        assertThat(bal(Ledger.CHARGEBACK_DEBT)).isEqualTo(-10_000);

        // New sales land, but nothing can be paid out until the chargeback is repaid.
        settledSale(6_000);
        var blocked = payout(1_000);
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(blocked.body().get("code").asString()).isEqualTo("chargeback_owed");

        settledSale(9_000);
        assertThat(bal("available")).isEqualTo(15_000);
        assertThat(payout(6_000).status()).as("payouts beyond what is owed are refused").isEqualTo(409);
        var allowed = payout(5_000);
        assertThat(allowed.status()).as(String.valueOf(allowed.body())).isEqualTo(200);
        assertThat(bal(Ledger.CHARGEBACK_DEBT)).as("repaid before the payout left").isZero();
        assertThat(bal("available")).isZero();
        assertThat(payout(1).status()).isEqualTo(409);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void aMerchantWhoWinsTheChargebackBackRepaysWhatItOwedFirst() {
        String ref = settledSale(8_000);
        assertThat(payout(8_000).status()).isEqualTo(200);
        settledSale(3_000);
        var opened = dispute(ref, 8_000);
        assertThat(opened.status()).isEqualTo(200);
        assertThat(opened.body().get("uncoveredAmount").asLong()).as("3,000 was there to take").isEqualTo(5_000);
        assertThat(bal("available")).isZero();
        assertThat(bal(Ledger.CHARGEBACK_DEBT)).isEqualTo(-5_000);

        String id = opened.body().get("id").asString();
        assertThat(api.call("POST", "/v1/ops/disputes/" + id + "/resolve", ops, null,
                Map.of("outcome", "merchant_won", "note", "Proof of delivery")).status()).isEqualTo(200);
        assertThat(bal(Ledger.CHARGEBACK_DEBT)).isZero();
        assertThat(bal("available")).as("8,000 back less the 5,000 that was owed").isEqualTo(3_000);
        assertThat(payout(3_000).status()).isEqualTo(200);
        assertThat(db.sql("""
                SELECT a.settled_amount FROM checkout_allocation a JOIN checkout c ON c.id = a.checkout_id
                WHERE c.reference = :r""").param("r", ref).query(Long.class).single())
                .as("a won dispute does not count the line as settled twice").isEqualTo(8_000);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void aMerchantWithEnoughBalanceIsUnaffected() {
        String ref = settledSale(4_000);
        var opened = dispute(ref, 4_000);
        assertThat(opened.status()).isEqualTo(200);
        assertThat(opened.body().get("uncoveredAmount").asLong()).isZero();
        assertThat(ledger.account(Ledger.code("merchant", merchant, Ledger.CHARGEBACK_DEBT, "GHS"))).isEmpty();
    }
}
