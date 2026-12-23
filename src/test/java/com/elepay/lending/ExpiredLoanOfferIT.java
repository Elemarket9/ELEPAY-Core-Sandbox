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

/** An approved loan never expires, so finance can pay it out after its own maturity date. */
class ExpiredLoanOfferIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired KillSwitchService killSwitches;
    @Autowired LendingConfigService lendingConfig;
    @Autowired JdbcClient db;
    @Autowired com.elepay.ledger.Ledger ledger;

    @BeforeEach void on() {
        killSwitches.setModuleEnabled("lending", true, "test", "test");
        killSwitches.setModuleEnabled("credit", true, "test", "test");
        lendingConfig.setLiveLendingEnabled(true);
    }

    @AfterEach void off() {
        lendingConfig.setLiveLendingEnabled(false);
        killSwitches.setModuleEnabled("lending", false, "test", "test");
        killSwitches.setModuleEnabled("credit", false, "test", "test");
    }

    @Test void loanPastItsMaturityDateCannotBeDisbursed() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("expired-owner-" + s);
        String merchant = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Stale Loan Ltd " + s,
                "tradingName", "Stale Loan", "kind", "merchant", "contactPhone", "+233241234567",
                "contactEmail", "stale" + s + "@example.com")).body().path("id").asString();
        var app = api.call("POST", "/v1/lending/merchants/" + merchant + "/loan-applications", owner, null,
                Map.of("productId", "a0000001-0000-0000-0000-000000000002", "amountPesewas", 1_000_000, "tenorDays", 90,
                        "purpose", "Stock", "monthlyTurnoverPesewas", 3_000_000));
        String appId = app.body().path("id").asString();
        var approved = api.call("POST", "/v1/ops/lending/applications/" + appId + "/approval",
                api.token("expired-risk-" + s, "risk_compliance"), null, Map.of("evidenceReference", "Statements checked"));
        assertThat(approved.status()).as(approved.body().toString()).isEqualTo(200);
        String contractId = approved.body().path("contract").path("id").asString();
        // Four months pass before the owner accepts (approval fixed the dates): the 90-day loan's maturity date is now behind us, and every installment is overdue.
        db.sql("UPDATE loan_contract SET start_date = start_date - 120, maturity_date = maturity_date - 120 WHERE id = ?::uuid")
                .param(contractId).update();
        String sha = api.call("GET", "/v1/lending/merchants/" + merchant + "/loans/" + contractId, owner, null, null)
                .body().path("termsSha256").asString();
        // The owner may still try to accept the stale offer; either step refusing is fine, paying it out is not.
        api.call("POST", "/v1/lending/merchants/" + merchant + "/loans/" + contractId + "/acceptance", owner, null,
                Map.of("termsSha256", sha));


        // Fund the lending pool so the payout is not refused for lack of money.
        ledger.openSystem(LoanContractService.FUNDING, "clearing", com.elepay.ledger.Ledger.GHS, false);
        String src = ledger.openSystem("system:test_lending_capital:GHS", "clearing", com.elepay.ledger.Ledger.GHS, true);
        ledger.post(com.elepay.ledger.Ledger.Posting.of("expired-fund", s, "capital", java.util.List.of(
                com.elepay.ledger.Ledger.Leg.debit(src, 1_000_000), com.elepay.ledger.Ledger.Leg.credit(LoanContractService.FUNDING, 1_000_000))));
        var paid = api.call("POST", "/v1/ops/lending/contracts/" + contractId + "/disbursement",
                api.token("expired-fin-" + s, "finance_ops"), null, null);
        assertThat(db.sql("SELECT disbursed_at IS NULL FROM loan_contract WHERE id = ?::uuid").param(contractId)
                .query(Boolean.class).single()).as("matured loan was paid out: " + paid.status() + " " + paid.body()).isTrue();
    }
}
