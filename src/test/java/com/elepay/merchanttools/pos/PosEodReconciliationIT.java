package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.ApiException;
import java.time.LocalDate;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;

/** A till shortfall stays on record until a manager corrects it (audit 2026-12-20, finding M2). */
class PosEodReconciliationIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired PosReconciliationService reconciliation;

    @Test
    void aCashierCannotReplaceAShortfallWithMatchingFigures() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("owner-" + s);
        var created = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Till " + s,
                "tradingName", "Till " + s, "kind", "merchant", "contactPhone", "0241234567"));
        UUID merchant = UUID.fromString(created.body().get("id").asString());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        UUID branch = UUID.fromString(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null,
                Map.of("name", "Osu")).body().get("id").asString());
        String subject = "till-" + s + "@shop.example";
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + subject, owner, null,
                Map.of("role", "cashier", "branchId", branch.toString())).status()).isEqualTo(200);
        String cashier = api.token(subject);

        var shortfall = api.call("POST", "/v1/pos/reconciliations", cashier, null,
                Map.of("merchantId", merchant, "declared", Map.of("CASH", 500)));
        assertThat(shortfall.status()).as(String.valueOf(shortfall.body())).isEqualTo(200);
        assertThat(shortfall.body().get("status").asString()).isEqualTo("VARIANCE");

        var hidden = api.call("POST", "/v1/pos/reconciliations", cashier, null,
                Map.of("merchantId", merchant, "declared", Map.of("CASH", 0)));
        assertThat(hidden.status()).as(String.valueOf(hidden.body())).isEqualTo(409);
        assertThat(hidden.body().get("code").asString()).isEqualTo("variance_needs_manager");
        var list = api.call("GET", "/v1/pos/reconciliations?merchantId=" + merchant, owner, null, null).body();
        assertThat(list.get(0).get("status").asString()).isEqualTo("VARIANCE");

        var corrected = api.call("POST", "/v1/pos/reconciliations", owner, null,
                Map.of("merchantId", merchant, "branchId", branch, "declared", Map.of("CASH", 0),
                        "notes", "Recounted with the cashier"));
        assertThat(corrected.status()).as(String.valueOf(corrected.body())).isEqualTo(200);
        assertThat(corrected.body().get("status").asString()).isEqualTo("MATCHED");
        assertThat(corrected.body().get("revision").asInt()).isEqualTo(2);
    }
    @Test
    void merchantAndBranchCannotBothReconcileSameDayConcurrently() throws Exception {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("owner-" + s);
        UUID merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null,
                Map.of("legalName", "Race " + s, "tradingName", "Race " + s, "kind", "merchant",
                        "contactPhone", "0241234567")).body().get("id").asString());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        UUID branch = UUID.fromString(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null,
                Map.of("name", "Accra")).body().get("id").asString());
        LocalDate day = LocalDate.now(PosReconciliationService.ACCRA);
        var whole = new PosReconciliationService.SubmitRequest(merchant, null, day, Map.of(TenderType.CASH, 0L), null, null);
        var scoped = new PosReconciliationService.SubmitRequest(merchant, branch, day, Map.of(TenderType.CASH, 0L), null, null);
        var results = new java.util.ArrayList<Future<String>>();
        try (var pool = Executors.newFixedThreadPool(2)) {
            // Block both INSERTs, not their initial reads, to force the old check-then-insert race.
            // After the fix one caller is instead blocked on the merchant-day advisory lock.
            new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                db.sql("LOCK TABLE pos_eod_reconciliation IN SHARE MODE").update();
                results.add(pool.submit(() -> attempt(whole)));
                results.add(pool.submit(() -> attempt(scoped)));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                long blocked = 0;
                while (System.nanoTime() < deadline) {
                    db.sql("SELECT pg_stat_clear_snapshot()").query((rs, i) -> true).single();
                    blocked = db.sql("""
                            SELECT count(*) FROM pg_stat_activity
                            WHERE pid <> pg_backend_pid() AND datname = current_database()
                              AND wait_event_type = 'Lock' AND
                              (query LIKE '%INSERT INTO pos_eod_reconciliation (%'
                               OR query LIKE '%pg_advisory_xact_lock(hashtextextended%')
                            """).query(Long.class).single();
                    if (blocked >= 2) break;
                    try { Thread.sleep(20); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
                }
                assertThat(blocked).as("both submissions must reach their respective database lock").isGreaterThanOrEqualTo(2);
            });
            assertThat(java.util.List.of(results.get(0).get(10, TimeUnit.SECONDS),
                    results.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("MATCHED", "reconciliation_scope_conflict");
        }
        assertThat(reconciliation.list(merchant, null, day, day)).hasSize(1);
    }

    @Test
    void previewMatchesSavedTotalsAfterRefund() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("owner-prev-" + s);
        UUID merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null,
                Map.of("legalName", "Prev " + s, "tradingName", "Prev " + s, "kind", "merchant",
                        "contactPhone", "0241234567")).body().get("id").asString());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-prev-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        UUID branch = UUID.fromString(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null,
                Map.of("name", "Osu")).body().get("id").asString());
        UUID orderId = UUID.randomUUID();
        db.sql("""
                INSERT INTO pos_order (id, merchant_id, branch_id, order_number, status, subtotal_pesewas, total_pesewas, paid_pesewas)
                VALUES (:id, :m, :b, :num, 'VOIDED', 10000, 10000, 0)""")
                .param("id", orderId).param("m", merchant).param("b", branch).param("num", "ORD-" + s).update();
        // Payment created yesterday (kept on yesterday's sales), refunded today (subtracted from today's drawer).
        db.sql("""
                INSERT INTO pos_tender_payment (id, order_id, tender_type, amount_pesewas, status, created_at, refunded_at)
                VALUES (:id, :o, 'CASH', 4000, 'REFUNDED', now() - interval '1 day', now())""")
                .param("id", UUID.randomUUID()).param("o", orderId).update();
        // Same-day cash payment (remains positive in today's preview and saved check).
        db.sql("""
                INSERT INTO pos_tender_payment (id, order_id, tender_type, amount_pesewas, status, created_at)
                VALUES (:id, :o, 'CASH', 6000, 'SUCCESS', now())""")
                .param("id", UUID.randomUUID()).param("o", orderId).update();

        LocalDate today = LocalDate.now(PosReconciliationService.ACCRA);
        var previewRes = api.call("GET",
                "/v1/pos/reconciliations/preview?merchantId=" + merchant + "&branchId=" + branch + "&date=" + today,
                owner, null, null);
        assertThat(previewRes.status()).as(String.valueOf(previewRes.body())).isEqualTo(200);
        assertThat(previewRes.body().get("recordedTotalPesewas").asLong()).isEqualTo(2000L);
        assertThat(previewRes.body().get("tenders").get(0).get("tenderType").asString()).isEqualTo("CASH");
        assertThat(previewRes.body().get("tenders").get(0).get("recordedPesewas").asLong()).isEqualTo(2000L);
        assertThat(previewRes.body().get("tenders").get(0).get("recordedCount").asInt()).isEqualTo(1);

        var saved = api.call("POST", "/v1/pos/reconciliations", owner, null,
                Map.of("merchantId", merchant, "branchId", branch, "businessDate", today.toString(),
                        "declared", Map.of("CASH", 2000)));
        assertThat(saved.status()).as(String.valueOf(saved.body())).isEqualTo(200);
        assertThat(saved.body().get("status").asString()).isEqualTo("MATCHED");
        assertThat(saved.body().get("recordedTotalPesewas").asLong())
                .isEqualTo(previewRes.body().get("recordedTotalPesewas").asLong());
    }

    private String attempt(PosReconciliationService.SubmitRequest request) {
        try {
            return reconciliation.submit(request, "test-owner", true).status();
        } catch (ApiException e) {
            return e.code();
        }
    }

}
