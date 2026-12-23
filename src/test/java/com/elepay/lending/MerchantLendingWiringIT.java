package com.elepay.lending;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.KillSwitchService;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Merchant applies, risk approves with evidence, the owner accepts the exact terms, finance disburses. */
class MerchantLendingWiringIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired KillSwitchService killSwitches;
    @Autowired JdbcClient db;
    @Autowired com.elepay.ledger.Ledger ledger;
    private boolean lendingBefore;

    @BeforeEach void on() {
        lendingBefore = killSwitches.isModuleEnabled("lending");
        creditBefore = killSwitches.isModuleEnabled("credit");
        killSwitches.setModuleEnabled("lending", true, "test", "test");
        killSwitches.setModuleEnabled("credit", true, "test", "test");
    }

    @AfterEach void off() {
        killSwitches.setModuleEnabled("lending", lendingBefore, "test", "test");
        killSwitches.setModuleEnabled("credit", creditBefore, "test", "test");
    }

    private boolean creditBefore;

    @Test void underwritingUsesTheMerchantsOwnSettlements() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        UUID merchant = UUID.randomUUID();
        String account = ledger.open("merchant", merchant, "available", com.elepay.ledger.Ledger.GHS);
        String src = ledger.openSystem("system:test_uw_src:GHS", "clearing", com.elepay.ledger.Ledger.GHS, true);
        ledger.post(com.elepay.ledger.Ledger.Posting.of("uw-test", s, "settlement", java.util.List.of(
                com.elepay.ledger.Ledger.Leg.debit(src, 250_000), com.elepay.ledger.Ledger.Leg.credit(account, 250_000))));
        var res = api.call("POST", "/v1/ops/credit/merchants/" + merchant + "/underwriting", api.token("risk-uw-" + s, "risk_compliance"), null, null);
        assertThat(res.status()).as(res.body().toString()).isEqualTo(200);
        assertThat(res.body().path("grossSalesPesewas").asLong()).isEqualTo(250_000);
        assertThat(res.body().path("operatingDays").asInt()).isEqualTo(1);
        assertThat(res.body().path("decision").path("decision").asString()).as("one day of trading is too short").isEqualTo("DECLINED");
        assertThat(api.call("POST", "/v1/ops/credit/merchants/" + merchant + "/underwriting", api.token("fin-uw-" + s, "finance_ops"), null, null)
                .status()).isEqualTo(403);
    }

    @Test void fullLoanJourneyHonoursAcceptanceAndSeparationOfDuties() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ownerSub = "owner-" + s;
        String owner = api.token(ownerSub);
        var m = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Akua Fabrics Ltd " + s, "tradingName", "Akua Fabrics", "kind", "merchant",
                "contactPhone", "+233241234567", "contactEmail", "akua" + s + "@example.com"));
        assertThat(m.status()).as(m.body().toString()).isIn(200, 201);
        String merchant = m.body().path("id").asString();

        var products = api.call("GET", "/v1/lending/merchants/" + merchant + "/loan-products", owner, null, null);
        assertThat(products.body().toString()).contains("MCA_01").doesNotContain("SME_WC_01");
        String mca = "a0000001-0000-0000-0000-000000000002";

        var app = api.call("POST", "/v1/lending/merchants/" + merchant + "/loan-applications", owner, null,
                Map.of("productId", mca, "amountPesewas", 1_000_000, "tenorDays", 90, "purpose", "Stock for Christmas",
                        "monthlyTurnoverPesewas", 3_000_000));
        assertThat(app.body().path("status").asString()).as(app.body().toString()).isEqualTo("REVIEW_REQUIRED");
        String appId = app.body().path("id").asString();

        String riskA = api.token("risk-" + s, "risk_compliance");
        assertThat(api.call("POST", "/v1/ops/lending/applications/" + appId + "/approval", riskA, null, Map.of()).status())
                .as("evidence is required").isEqualTo(400);
        var approved = api.call("POST", "/v1/ops/lending/applications/" + appId + "/approval", riskA, null,
                Map.of("evidenceReference", "Bank statements Sep-Nov checked"));
        assertThat(approved.status()).as(approved.body().toString()).isEqualTo(200);
        String contractId = approved.body().path("contract").path("id").asString();
        assertThat(approved.body().path("accepted").asBoolean()).isFalse();

        var terms = api.call("GET", "/v1/lending/merchants/" + merchant + "/loans/" + contractId, owner, null, null);
        String sha = terms.body().path("termsSha256").asString();
        assertThat(api.call("POST", "/v1/lending/merchants/" + merchant + "/loans/" + contractId + "/acceptance", owner, null,
                Map.of("termsSha256", "0".repeat(64))).status()).isEqualTo(400);
        assertThat(api.call("POST", "/v1/lending/merchants/" + merchant + "/loans/" + contractId + "/acceptance",
                api.token("stranger-" + s), null, Map.of("termsSha256", sha)).status()).isIn(403, 404);
        var accepted = api.call("POST", "/v1/lending/merchants/" + merchant + "/loans/" + contractId + "/acceptance", owner, null,
                Map.of("termsSha256", sha));
        assertThat(accepted.body().path("accepted").asBoolean()).as(accepted.body().toString()).isTrue();

        String finance = api.token("fin-" + s, "finance_ops");
        var refused = api.call("POST", "/v1/ops/lending/contracts/" + contractId + "/disbursement", finance, null, null);
        assertThat(refused.status()).as("live lending is off until licensed").isEqualTo(409);
        assertThat(db.sql("SELECT disbursed_at IS NULL FROM loan_contract WHERE id = ?::uuid").param(contractId)
                .query(Boolean.class).single()).isTrue();

        assertThat(api.call("POST", "/v1/ops/lending/products", riskA, null, Map.of("code", "X1")).status()).isEqualTo(403);
    }

    @Test void riskCanDeclineAndOnlyTheOwnerApplies() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("owner2-" + s);
        String merchant = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Kwesi Hardware " + s, "tradingName", "Kwesi Hardware", "kind", "merchant",
                "contactPhone", "+233241234568", "contactEmail", "kwesi" + s + "@example.com")).body().path("id").asString();
        var app = api.call("POST", "/v1/lending/merchants/" + merchant + "/loan-applications", owner, null,
                Map.of("productId", "a0000001-0000-0000-0000-000000000002", "amountPesewas", 500_000, "tenorDays", 60,
                        "purpose", "Cement stock", "monthlyTurnoverPesewas", 2_000_000));
        String appId = app.body().path("id").asString();
        assertThat(api.call("POST", "/v1/lending/merchants/" + merchant + "/loan-applications", owner, null,
                Map.of("productId", "a0000001-0000-0000-0000-000000000002", "amountPesewas", 500_000, "tenorDays", 60,
                        "purpose", "Again", "monthlyTurnoverPesewas", 2_000_000)).status()).isEqualTo(409);
        var declined = api.call("POST", "/v1/ops/lending/applications/" + appId + "/decline",
                api.token("risk2-" + s, "risk_compliance"), null, Map.of("reason", "Turnover not evidenced"));
        assertThat(declined.body().path("status").asString()).as(declined.body().toString()).isEqualTo("REJECTED");
    }
}
