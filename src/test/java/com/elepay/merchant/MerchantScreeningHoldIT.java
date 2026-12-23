package com.elepay.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/** A merchant whose PEP screening is flagged cannot be approved by onboarding (audit 2026-12-20, finding CMP-2). */
@TestPropertySource(properties = "elepay.security.dual-control.enforced=true")
class MerchantScreeningHoldIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;

    private UUID apply(TestApi api, String owner, String name) {
        var m = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", name, "tradingName", name,
                "kind", "merchant", "contactPhone", "0241112233"));
        assertThat(m.status()).as(String.valueOf(m.body())).isEqualTo(200);
        return UUID.fromString(m.body().get("id").asString());
    }

    @Test
    void aFlaggedScreeningHoldsApprovalUntilComplianceClearsIt() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("onb-" + s, "ops");
        String owner = api.token("owner-" + s);
        UUID flagged = apply(api, owner, "Flagged " + s);
        UUID clean = apply(api, owner, "Clean " + s);
        UUID pepCase = UUID.randomUUID();
        db.sql("""
                INSERT INTO pep_screening_case (id, customer_id, query_name, match_confidence, status)
                VALUES (:id, :m, 'Flagged', 0.97, 'REJECTED')""").param("id", pepCase).param("m", flagged).update();
        Map<String, Object> approve = Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 0);

        var held = api.call("POST", "/v1/ops/merchants/" + flagged + "/review", ops, null, approve);
        assertThat(held.status()).as(String.valueOf(held.body())).isEqualTo(409);
        assertThat(held.body().get("code").asString()).isEqualTo("screening_hold");
        assertThat(db.sql("SELECT status FROM merchant WHERE id = :id").param("id", flagged).query(String.class).single())
                .isEqualTo("pending_review");

        var ok = api.call("POST", "/v1/ops/merchants/" + clean + "/review", ops, null, approve);
        assertThat(ok.status()).as(String.valueOf(ok.body())).isEqualTo(200);

        db.sql("UPDATE pep_screening_case SET status = 'APPROVED_BY_SENIOR' WHERE id = :id").param("id", pepCase).update();
        var cleared = api.call("POST", "/v1/ops/merchants/" + flagged + "/review", ops, null, approve);
        assertThat(cleared.status()).as(String.valueOf(cleared.body())).isEqualTo(200);
    }

    @Autowired com.elepay.compliance.SanctionsScreeningService sanctions;

    @Test
    void aSanctionsMatchOnTheTradingNameHoldsApprovalUntilTheAlertIsCleared() {
        // Restaurant audit 2026-12-20: onboarding checked only the legal name, against the PEP list only.
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("onb-" + s, "ops");
        String owner = api.token("owner-" + s);
        String listed = "Zebulon Quixote Grill " + s;
        var entry = new com.elepay.compliance.SanctionsScreeningService.SanctionEntry(UUID.randomUUID(), "TEST",
                "1", listed, "ENTITY", "Z000", null, "audit test", true);
        sanctions.addSanctionEntry(entry);
        try {
            var m = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Kwame Foods Limited " + s,
                    "tradingName", listed, "kind", "merchant", "contactPhone", "0241112233"));
            assertThat(m.status()).as(String.valueOf(m.body())).isEqualTo(200);
            UUID merchant = UUID.fromString(m.body().get("id").asString());
            Map<String, Object> approve = Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 0);
            var held = api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, approve);
            assertThat(held.status()).as(String.valueOf(held.body())).isEqualTo(409);
            assertThat(held.body().get("code").asString()).isEqualTo("screening_hold");

            db.sql("UPDATE sanctions_screening_alert SET disposition = 'FALSE_POSITIVE' WHERE customer_id = :m")
                    .param("m", merchant).update();
            assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, approve).status())
                    .isEqualTo(200);
        } finally {
            sanctions.addSanctionEntry(new com.elepay.compliance.SanctionsScreeningService.SanctionEntry(entry.id(),
                    "TEST", "1", listed, "ENTITY", "Z000", null, "audit test", false));
        }
    }

    private static UUID proposal(TestApi.Response held) {
        assertThat(held.status()).as(String.valueOf(held.body())).isEqualTo(202);
        String detail = held.body().get("detail").asString();
        return UUID.fromString(detail.substring(detail.lastIndexOf(' ') + 1));
    }

    @Test
    void aReactivationApprovedAfterTheScreeningWasFlaggedIsRefused() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("onb-" + s, "ops");
        String ops2 = api.token("onb2-" + s, "ops", "ops_admin");
        String owner = api.token("owner-" + s);
        UUID merchant = apply(api, owner, "Later " + s);
        Map<String, Object> approve = Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 0);
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, approve).status()).isEqualTo(200);
        UUID suspend = proposal(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                Map.of("decision", "suspend")));
        assertThat(api.call("POST", "/v1/ops/maker-checker/proposals/" + suspend + "/approve", ops2, null, Map.of()).status())
                .isEqualTo(200);
        UUID reactivate = proposal(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, approve));
        db.sql("""
                INSERT INTO pep_screening_case (id, customer_id, query_name, match_confidence, status)
                VALUES (:id, :m, 'Later', 0.97, 'SENIOR_REVIEW_REQUIRED')""").param("id", UUID.randomUUID()).param("m", merchant).update();

        var refused = api.call("POST", "/v1/ops/maker-checker/proposals/" + reactivate + "/approve", ops2, null, Map.of());
        assertThat(refused.status()).as(String.valueOf(refused.body())).isEqualTo(409);
        assertThat(refused.body().get("code").asString()).isEqualTo("screening_hold");
        assertThat(db.sql("SELECT status FROM merchant WHERE id = :id").param("id", merchant).query(String.class).single())
                .isEqualTo("suspended");
    }
}
