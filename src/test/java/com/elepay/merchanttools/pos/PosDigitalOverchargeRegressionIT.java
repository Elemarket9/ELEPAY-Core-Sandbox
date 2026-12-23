package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.ApiException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A full-bill digital checkout must never be opened beside other open checkouts or a split plan, or the customer
 * is charged for more than the bill (audit 2026-12-20, finding POS-1).
 */
class PosDigitalOverchargeRegressionIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired PosOrderService orders;
    @Autowired PosSplitBillService splits;
    @Autowired PosTerminalService terminals;
    @Autowired PosCashierService cashiers;
    @Autowired JdbcClient db;
    @Autowired com.elepay.rails.SimulatedRail simulated;
    @Autowired com.elepay.ledger.Ledger ledger;

    TestApi api;
    UUID merchant, till;
    PosCashierService.Cashier ama;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("ops-" + s, "ops");
        String owner = api.token("owner-" + s);
        var m = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Over " + s, "tradingName", "Over " + s,
                "kind", "merchant", "contactPhone", "0241112233"));
        assertThat(m.status()).as(String.valueOf(m.body())).isEqualTo(200);
        merchant = UUID.fromString(m.body().get("id").asString());
        var reviewed = api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 0));
        assertThat(reviewed.status()).as(String.valueOf(reviewed.body())).isEqualTo(200);
        till = terminals.registerTerminal(merchant, null, "SN-" + s, "PAX").id();
        ama = cashiers.registerCashier(merchant, "Ama", "1234", "A-" + s);
    }

    PosOrderService.PosOrder order(long price) {
        return orders.createOrder(merchant, null, till, ama.id(), null,
                List.of(new PosOrderService.OrderItemInput(null, "Waakye", BigDecimal.ONE, price, 0, 0, "[]", null, null, null)),
                0, 0, 0, "STANDARD");
    }

    PosOrderService.TenderResult momo(UUID order, long amount, String splitKey) {
        return orders.initiateTender(order, new PosOrderService.TenderRequest(
                TenderType.MOMO, amount, splitKey, "0241000000", "mtn", null, null), "till");
    }

    long openCheckoutTotal(UUID order) {
        return db.sql("SELECT COALESCE(sum(amount), 0) FROM pos_checkout_link WHERE order_id = :o AND status = 'open'")
                .param("o", order).query(Long.class).single();
    }

    @Test
    void fullBillCheckoutIsRefusedWhileASplitShareIsBeingPaid() {
        var o = order(10_000);
        splits.createEvenSplit(o.id(), 2);
        momo(o.id(), 5_000, "even:1");

        assertThatThrownBy(() -> orders.startDigital(o.id(), "till"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("split_key_required"));
        assertThat(openCheckoutTotal(o.id())).as("open checkouts never exceed the bill").isLessThanOrEqualTo(10_000);
    }

    @Test
    void splitKeyIsRefusedOnABillWithNoSplitPlan() {
        var o = order(10_000);
        assertThatThrownBy(() -> momo(o.id(), 5_000, "x"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("split_not_found"));
        assertThat(openCheckoutTotal(o.id())).isZero();
    }
    @Test
    void directExternalTenderCannotInventSplitKey() {
        var o = order(10_000);
        assertThatThrownBy(() -> orders.addTenderPayment(o.id(), TenderType.BANK_TRANSFER, 5_000, "BANK-001", "bogus"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("split_not_found"));
        assertThat(orders.listTenderPayments(o.id())).isEmpty();
        assertThat(orders.getOrder(o.id()).orElseThrow().paidPesewas()).isZero();
    }

    @Test
    void splitCheckoutCancellationAndConfirmationRequireExplicitShare() {
        var o = order(10_000);
        splits.createEvenSplit(o.id(), 2);
        for (String key : List.of("even:1", "even:2")) {
            orders.initiateTender(o.id(), new PosOrderService.TenderRequest(
                    TenderType.WALLET, 5_000L, key, null, null, null, null), "till");
        }
        assertThatThrownBy(() -> orders.cancelDigital(o.id(), "till"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("split_key_required"));
        assertThatThrownBy(() -> orders.confirmDigital(o.id()))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("split_key_required"));
        assertThat(openCheckoutTotal(o.id())).isEqualTo(10_000);
        orders.cancelDigital(o.id(), "even:1", "till");
        var plan = splits.listSplits(o.id());
        assertThat(plan.subBills().get(0).openCheckoutRef()).isNull();
        assertThat(plan.subBills().get(1).openCheckoutRef()).isNotBlank();
        assertThat(openCheckoutTotal(o.id())).isEqualTo(5_000);
    }

    private void settleRail(String reference) {
        record Rail(String reference, long amount) {}
        Rail rail = db.sql("""
                SELECT r.reference, r.amount FROM rail_transaction r JOIN payment_attempt p ON p.rail_tx = r.id
                JOIN checkout c ON c.id = p.checkout_id WHERE c.reference = :ref
                """).param("ref", reference).query(Rail.class).single();
        simulated.settle(rail.reference(), true);
        var callback = simulated.callback(rail.reference(), "succeeded", rail.amount());
        for (int i = 0; i < 2; i++) {
            int code = api.http.post().uri("/v1/rails/sandbox/callbacks").header("x-sandbox-signature", callback.getKey())
                    .header("Content-Type", "application/json").body(callback.getValue())
                    .exchange((req, res) -> res.getStatusCode().value());
            assertThat(code).isEqualTo(200);
        }
        assertThat(db.sql("SELECT status FROM checkout WHERE reference = :ref").param("ref", reference)
                .query(String.class).single()).isEqualTo("paid");
    }

    @Test
    void signedRailCallbacksCommitPosSplitPaymentsAndGhqrIntentExactlyOnce() {
        var o = order(10_000);
        splits.createEvenSplit(o.id(), 2);
        var first = orders.initiateTender(o.id(), new PosOrderService.TenderRequest(
                TenderType.GHQR, 5_000L, "even:1", null, null, "payer@example.test", null), "till");
        var second = momo(o.id(), 5_000L, "even:2");
        settleRail(first.checkoutRef());
        assertThat(orders.getOrder(o.id()).orElseThrow().paidPesewas()).isEqualTo(5_000L);
        assertThat(splits.listSplits(o.id()).subBills().getFirst().status()).isEqualTo("PAID");
        assertThat(orders.confirmDigital(o.id(), "even:1").paidPesewas()).isEqualTo(5_000);
        assertThatThrownBy(() -> orders.confirmDigital(o.id()))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("split_key_required"));
        assertThat(db.sql("SELECT status FROM ghqr_dynamic_intent WHERE qr_reference = :ref")
                .param("ref", first.checkoutRef()).query(String.class).single()).isEqualTo("PAID");
        settleRail(second.checkoutRef());
        assertThat(orders.getOrder(o.id()).orElseThrow().status()).isEqualTo("PAID");
        assertThat(orders.getOrder(o.id()).orElseThrow().paidPesewas()).isEqualTo(10_000);
        assertThat(orders.listTenderPayments(o.id())).hasSize(2);
        assertThat(splits.listSplits(o.id()).subBills()).allSatisfy(b -> assertThat(b.status()).isEqualTo("PAID"));
        assertThat(ledger.integrity().ok()).isTrue();
    }

}
