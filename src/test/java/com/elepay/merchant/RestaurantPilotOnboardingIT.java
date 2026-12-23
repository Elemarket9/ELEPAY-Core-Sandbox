package com.elepay.merchant;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.CustodyMode;
import com.elepay.common.PaymentCustody;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

class RestaurantPilotOnboardingIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired PaymentCustody custody;

    @Test void ownerApplicationOpsApprovalAndFirstTestShiftStayScopedToThePilotBusiness() {
        var api = new TestApi(port);
        var ownerSubject = "restaurant-owner-" + UUID.randomUUID();
        var owner = api.token(ownerSubject);
        var ops = api.token("restaurant-ops-" + UUID.randomUUID(), "ops");
        String key = UUID.randomUUID().toString();
        var application = Map.of("legalName", "Pilot Dining Ltd", "tradingName", "Pilot Dining", "kind", "merchant",
                "contactPhone", "0241234567");
        var standard = api.call("POST", "/v1/merchants", owner, null, application);
        assertThat(standard.status()).isEqualTo(200);
        assertThat(standard.body().get("restaurantPilot").asBoolean()).isFalse();
        String applyPath = "/v1/merchants/restaurant-pilot";
        var started = api.call("POST", applyPath, owner, key, application);
        assertThat(started.status()).isEqualTo(200);
        var merchant = UUID.fromString(started.body().get("id").asString());
        assertThat(started.body().get("restaurantPilot").asBoolean()).isTrue();
        assertThat(started.body().get("role").asString()).isEqualTo("owner");
        assertThat(started.body().get("status").asString()).isEqualTo("pending_review");
        var repeated = api.call("POST", applyPath, owner, key, application);
        assertThat(repeated.status()).isEqualTo(200);
        assertThat(repeated.body().get("id").asString()).isEqualTo(merchant.toString());
        assertThat(custody.merchantCustody(merchant).storedMode()).isEqualTo(CustodyMode.NON_CUSTODIAL);

        String queue = "/v1/ops/merchants?status=pending_review&restaurantPilot=true";
        var queued = api.call("GET", queue, ops, null, null);
        assertThat(queued.status()).isEqualTo(200);
        assertThat(queued.body().toString()).contains(merchant.toString()).doesNotContain(standard.body().get("id").asString());
        String prefix = "/v1/ops/merchants/" + merchant;
        var approved = api.call("POST", prefix + "/review", ops, null,
                Map.of("decision", "approve", "note", "Restaurant pilot application checked"));
        assertThat(approved.status()).isEqualTo(200);
        assertThat(approved.body().get("status").asString()).isEqualTo("active");
        assertThat(api.call("GET", "/v1/merchants/" + merchant, owner, null, null).body().get("status").asString())
                .isEqualTo("active");
        assertThat(custody.modeFor(merchant)).isEqualTo(CustodyMode.NON_CUSTODIAL);

        var cashier = api.call("POST", "/v1/pos/cashiers/register", owner, null,
                Map.of("merchantId", merchant, "name", "Pilot cashier", "badgeNumber", "TEST-PILOT", "pin", "7318"));
        assertThat(cashier.status()).isEqualTo(200);
        var roster = api.call("GET", "/v1/pos/cashiers/merchant/" + merchant, owner, null, null);
        assertThat(roster.status()).isEqualTo(200);
        assertThat(roster.body().toString()).contains("Pilot cashier").doesNotContain("pin", "badgeNumber", "TEST-PILOT");
        var members = api.call("GET", "/v1/merchants/" + merchant + "/members", owner, null, null);
        assertThat(members.status()).isEqualTo(200);
        assertThat(members.body().toString()).contains(ownerSubject, "owner");

        var check = Map.of("note", "Pilot walkthrough: waiter order, kitchen ticket, receipt and closeout checked");
        String checkPath = prefix + "/restaurant-pilot/first-shift";
        var recorded = api.call("POST", checkPath, ops, null, check);
        assertThat(recorded.status()).isEqualTo(200);
        var time = recorded.body().get("restaurantPilotFirstShiftCheckedAt").asString();
        assertThat(time).isNotBlank();
        var repeatCheck = api.call("POST", checkPath, ops, null, check);
        assertThat(repeatCheck.status()).isEqualTo(200);
        assertThat(repeatCheck.body().get("restaurantPilotFirstShiftCheckedAt").asString()).isEqualTo(time);
        assertThat(db.sql("SELECT count(*) FROM merchant WHERE created_by = :owner AND restaurant_pilot")
                .param("owner", ownerSubject).query(Long.class).single()).isEqualTo(1L);
    }
}
