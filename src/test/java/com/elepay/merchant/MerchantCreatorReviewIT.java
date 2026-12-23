package com.elepay.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.StaffTokens;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The person who applied for a merchant cannot approve it from another sign-in of the same account
 * (audit 2026-12-20, finding G1).
 */
class MerchantCreatorReviewIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;

    @Test
    void theCreatorCannotApproveTheirOwnMerchantFromASecondSignIn() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        var staff = StaffTokens.account(db, "ops", "active");
        // Applied with a token whose subject is the account id...
        String byId = StaffTokens.token("elepay-native", staff.id(), staff.id().toString(), List.of("ops"),
                List.of("pwd", "email_otp", "sms_otp", "hwk"), java.time.Instant.now());
        var created = api.call("POST", "/v1/merchants", byId, null, Map.of("legalName", "Self " + s,
                "tradingName", "Self " + s, "kind", "merchant", "contactPhone", "0241112233"));
        assertThat(created.status()).as(String.valueOf(created.body())).isEqualTo(200);
        UUID merchant = UUID.fromString(created.body().get("id").asString());
        Map<String, Object> approve = Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 0);

        // ...then reviewed with the same account's e-mail sign-in, and with the e-mail in upper case.
        var byEmail = api.call("POST", "/v1/ops/merchants/" + merchant + "/review",
                StaffTokens.keySignIn(staff, "ops"), null, approve);
        assertThat(byEmail.status()).as(String.valueOf(byEmail.body())).isEqualTo(403);
        String upper = StaffTokens.token("elepay-native", null, staff.email().toUpperCase(java.util.Locale.ROOT),
                List.of("ops"), List.of("pwd", "email_otp", "sms_otp", "hwk"), java.time.Instant.now());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", upper, null, approve).status())
                .isEqualTo(403);
        assertThat(db.sql("SELECT status FROM merchant WHERE id = :id").param("id", merchant).query(String.class).single())
                .isEqualTo("pending_review");

        var colleague = StaffTokens.account(db, "ops", "active");
        var ok = api.call("POST", "/v1/ops/merchants/" + merchant + "/review", StaffTokens.keySignIn(colleague, "ops"),
                null, approve);
        assertThat(ok.status()).as(String.valueOf(ok.body())).isEqualTo(200);
    }
}
