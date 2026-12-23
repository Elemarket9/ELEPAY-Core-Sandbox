package com.elepay.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.ledger.Ledger;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Finance uploads bank statements and takes signed balance snapshots; other staff and users cannot. */
class FinanceEvidenceOpsIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;

    private static String statement(String ref) {
        return """
                :20:%s
                :25:1010001234567
                :28C:%05d/001
                :60F:C260301GHS10000,00
                :61:2603010301CR1500,50NTRFNONREF//TX-REF-001
                :86:INSTANT PAY TRANSFER
                :61:2603010301DR500,00NTRFNONREF//TX-REF-002
                :86:MERCHANT SETTLEMENT PAYOUT
                :62F:C260301GHS11000,50
                -
                """.formatted(ref, Math.floorMod(ref.hashCode(), 99_999));
    }

    @Test void financeUploadsAStatementAndSeesItListed() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String finance = api.token("fin-" + s, "finance_ops");
        String ref = "STAT-" + s;
        var uploaded = api.call("POST", "/v1/ops/bank-statements", finance, null, Map.of("bankCode", "TESTBANK", "mt940", statement(ref)));
        assertThat(uploaded.status()).as(uploaded.body().toString()).isEqualTo(200);
        assertThat(uploaded.body().path("totalLines").asInt()).isEqualTo(2);
        assertThat(uploaded.body().path("closingBalancePesewas").asLong()).isEqualTo(1_100_050);
        var listed = api.call("GET", "/v1/ops/bank-statements", finance, null, null);
        assertThat(listed.body().toString()).contains(uploaded.body().path("batchReference").asString());

        assertThat(api.call("POST", "/v1/ops/bank-statements", finance, null, Map.of("bankCode", "TESTBANK", "mt940", "not a statement"))
                .status()).isEqualTo(400);
        assertThat(api.call("POST", "/v1/ops/bank-statements", api.token("sup-" + s, "support_agent"), null,
                Map.of("bankCode", "TESTBANK", "mt940", statement(ref + "X"))).status()).isEqualTo(403);
        assertThat(api.call("GET", "/v1/ops/bank-statements", api.token("u-" + s), null, null).status()).isEqualTo(403);
    }

    @Test void financeSnapshotsALedgerAccountAndVerifiesIt() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String finance = api.token("fin-" + s, "finance_ops");
        UUID owner = UUID.randomUUID();
        String available = ledger.open("merchant", owner, "available", Ledger.GHS);
        ledger.openSystem("system:clearing:snapshot-test:GHS", "clearing", Ledger.GHS, true);
        ledger.post(Ledger.Posting.of("snapshot-test", "snap-" + s, "test", List.of(
                Ledger.Leg.debit("system:clearing:snapshot-test:GHS", 4_200), Ledger.Leg.credit(available, 4_200))));

        var snap = api.call("POST", "/v1/ops/ledger/snapshots", finance, null, Map.of("accountCode", available));
        assertThat(snap.status()).as(snap.body().toString()).isEqualTo(200);
        assertThat(snap.body().path("snapshotBalance").asLong()).isEqualTo(4_200);
        var verified = api.call("GET", "/v1/ops/ledger/snapshots/" + snap.body().path("id").asString() + "/verification", finance, null, null);
        assertThat(verified.body().path("valid").asBoolean()).as(verified.body().toString()).isTrue();
        assertThat(verified.body().path("signatureValid").asBoolean()).isTrue();
        assertThat(api.call("POST", "/v1/ops/ledger/snapshots", finance, null, Map.of("accountCode", "merchant:nope")).status()).isEqualTo(404);
        assertThat(api.call("POST", "/v1/ops/ledger/snapshots", api.token("u-" + s), null, Map.of("accountCode", available)).status()).isEqualTo(403);
    }
}
