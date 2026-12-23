package com.elepay.bills;

import com.elepay.PostgresTestBase;
import com.elepay.ledger.Ledger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class BulkAirtimeBatchEngineTest extends PostgresTestBase {

    @Autowired
    private org.springframework.jdbc.core.simple.JdbcClient db;

    @Autowired
    private BulkAirtimeBatchEngine liveEngine;

    /** Every network reported as connected, but no delivery acknowledgement exists. */
    private BulkAirtimeBatchEngine bulkEngine;

    @org.junit.jupiter.api.BeforeEach
    void connectedCarriers() {
        bulkEngine = new BulkAirtimeBatchEngine(db, ledger, new DefaultCarrierIntegrationClient() {
            @Override public boolean isConfigured(String code) { return true; }
        });
    }

    @Test
    @DisplayName("Refuses airtime while no carrier connection confirms delivery, and takes no money")
    void refusesWithoutCarrierConnection() {
        UUID sponsor = UUID.randomUUID();
        fund(sponsor, 10_000L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> liveEngine.processBatch(sponsor, "NO-CARRIER",
                        List.of(new BulkAirtimeBatchEngine.AirtimeBatchItem("+233241112233", "MTN", 5000L, "I-1"))))
                .isInstanceOf(com.elepay.common.ApiException.class)
                .hasMessageContaining("not available");
        assertThat(ledger.balance(com.elepay.wallet.CustomerDirectory.available(sponsor))).isEqualTo(10_000L);
    }

    @Autowired
    private Ledger ledger;

    /** Tops up a customer's wallet from sandbox clearing so the purchase has real funds to draw on. */
    private void fund(UUID customerId, long pesewas) {
        String wallet = ledger.open("customer", customerId, "available", Ledger.GHS);
        ledger.post(Ledger.Posting.of("airtime-test-funding-" + customerId, customerId.toString(), "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), pesewas),
                Ledger.Leg.credit(wallet, pesewas))));
    }

    @Test
    @DisplayName("Even configured carriers cannot cause a simulated debit or delivery")
    void testBulkAirtimeBatch() {
        UUID sponsorId = UUID.randomUUID();
        String batchRef = "CORP-PAYROLL-AIRTIME-" + UUID.randomUUID().toString().substring(0, 6);

        var items = List.of(
                new BulkAirtimeBatchEngine.AirtimeBatchItem("+233241112233", "MTN", 5000L, "ITEM-1"),
                new BulkAirtimeBatchEngine.AirtimeBatchItem("+233202223344", "TELECEL", 2000L, "ITEM-2"),
                new BulkAirtimeBatchEngine.AirtimeBatchItem("+233263334455", "AIRTELTIGO", 3000L, "ITEM-3")
        );

        fund(sponsorId, 10_000L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> bulkEngine.processBatch(sponsorId, batchRef, items))
                .isInstanceOf(com.elepay.common.ApiException.class)
                .hasMessageContaining("not available");
        assertThat(ledger.balance(com.elepay.wallet.CustomerDirectory.available(sponsorId))).isEqualTo(10_000L);
        assertThat(db.sql("SELECT count(*) FROM bill_payment_transaction WHERE customer_id = ?")
                .param(sponsorId).query(Long.class).single()).isZero();
    }
}
