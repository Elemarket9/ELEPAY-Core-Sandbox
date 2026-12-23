package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Restaurant audit 2026-12-20: shifts belong to the cashier who opened them, and leavers can be switched off. */
class TillStaffControlsIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;

    private TestApi api;
    private String owner;
    private UUID merchant;
    private UUID branch;
    private String s;

    @BeforeEach
    void restaurant() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        owner = api.token("owner-" + s);
        merchant = id(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Till Staff " + s,
                "tradingName", "Till Staff " + s, "kind", "merchant", "contactPhone", "0241234567")).body());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        branch = id(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", "Osu")).body());
    }

    @Test
    void aShiftOpensAndClosesOnlyWithTheCashiersPinAManagerOrTheOwner() {
        UUID terminal = terminal();
        UUID alice = cashier("Alice", "1357", "A-" + s, "CASHIER");
        cashier("Boss", "4826", "M-" + s, "MANAGER");
        String bob = member("bob", "cashier");

        var noPin = open(bob, terminal, alice, null);
        assertThat(noPin.status()).isEqualTo(403);
        assertThat(noPin.body().get("code").asString()).isEqualTo("cashier_pin_required");
        assertThat(open(bob, terminal, alice, "9999").body().get("code").asString()).isEqualTo("cashier_pin_invalid");
        var opened = open(bob, terminal, alice, "1357");
        assertThat(opened.status()).as(String.valueOf(opened.body())).isEqualTo(200);
        String shift = opened.body().get("id").asString();
        assertThat(open(bob, terminal, alice, "1357").body().get("code").asString()).isEqualTo("shift_open");

        var silent = api.call("POST", "/v1/pos/shifts/" + shift + "/close", bob, null, Map.of("closingBalancePesewas", 0));
        assertThat(silent.status()).isEqualTo(403);
        var wrongManager = api.call("POST", "/v1/pos/shifts/" + shift + "/close", bob, null, Map.of(
                "closingBalancePesewas", 0, "managerBadgeNumber", "M-" + s, "managerPin", "0000"));
        assertThat(wrongManager.status()).isEqualTo(403);
        var byManager = api.call("POST", "/v1/pos/shifts/" + shift + "/close", bob, null, Map.of(
                "closingBalancePesewas", 0, "managerBadgeNumber", "M-" + s, "managerPin", "4826"));
        assertThat(byManager.status()).as(String.valueOf(byManager.body())).isEqualTo(200);

        String second = open(owner, terminal, alice, "1357").body().get("id").asString();
        assertThat(api.call("POST", "/v1/pos/shifts/" + second + "/close", owner, null,
                Map.of("closingBalancePesewas", 0)).status()).as("an owner may close any drawer").isEqualTo(200);
        assertThat(db.sql("SELECT count(*) FROM audit_log WHERE action IN ('pos.shift_opened','pos.shift_closed') AND subject LIKE 'pos_shift:%' AND details::text LIKE :c")
                .param("c", "%" + alice + "%").query(Long.class).single()).isEqualTo(4);
    }

    @Test
    void aLeaverIsTurnedOffAndAForgottenPinIsReplaced() {
        UUID terminal = terminal();
        UUID kofi = cashier("Kofi", "2468", "K-" + s, "MANAGER");
        String cashierLogin = member("esi", "cashier");
        String path = "/v1/pos/cashiers/" + kofi;

        assertThat(api.call("PUT", path + "/active", cashierLogin, null, Map.of("active", false)).status())
                .as("only an owner or admin turns staff off").isIn(403, 404);
        String shift = open(owner, terminal, kofi, "2468").body().get("id").asString();
        assertThat(api.call("PUT", path + "/active", owner, null, Map.of("active", false)).body().get("code").asString())
                .isEqualTo("cashier_shift_open");
        assertThat(api.call("POST", "/v1/pos/shifts/" + shift + "/close", owner, null,
                Map.of("closingBalancePesewas", 0)).status()).isEqualTo(200);

        var off = api.call("PUT", path + "/active", owner, null, Map.of("active", false));
        assertThat(off.status()).as(String.valueOf(off.body())).isEqualTo(200);
        assertThat(api.call("POST", "/v1/pos/cashiers/auth", owner, null, Map.of("merchantId", merchant,
                "badgeNumber", "K-" + s, "pin", "2468")).status()).isEqualTo(401);
        assertThat(open(owner, terminal, kofi, "2468").status()).isEqualTo(403);

        assertThat(api.call("PUT", path + "/active", owner, null, Map.of("active", true)).status()).isEqualTo(200);
        assertThat(api.call("PUT", path + "/pin", owner, null, Map.of("pin", "12")).status()).isEqualTo(400);
        assertThat(api.call("PUT", path + "/pin", owner, null, Map.of("pin", "8642")).status()).isEqualTo(200);
        assertThat(api.call("POST", "/v1/pos/cashiers/auth", owner, null, Map.of("merchantId", merchant,
                "badgeNumber", "K-" + s, "pin", "2468")).status()).as("the old PIN stops working").isEqualTo(401);
        assertThat(api.call("POST", "/v1/pos/cashiers/auth", owner, null, Map.of("merchantId", merchant,
                "badgeNumber", "K-" + s, "pin", "8642")).status()).isEqualTo(200);

        assertThat(db.sql("SELECT array_agg(action ORDER BY id)::text FROM audit_log WHERE subject = :s")
                .param("s", "pos_cashier:" + kofi).query(String.class).single())
                .contains("pos.cashier_registered", "pos.cashier_deactivated", "pos.cashier_reactivated", "pos.cashier_pin_reset");
    }

    private TestApi.Response open(String who, UUID terminal, UUID cashier, String pin) {
        var body = new java.util.HashMap<String, Object>(Map.of("terminalId", terminal, "cashierId", cashier,
                "merchantId", merchant, "openingBalancePesewas", 0));
        if (pin != null) body.put("cashierPin", pin);
        return api.call("POST", "/v1/pos/shifts/open", who, null, body);
    }

    private UUID cashier(String name, String pin, String badge, String role) {
        var res = api.call("POST", "/v1/pos/cashiers/register", owner, null, Map.of("merchantId", merchant,
                "name", name, "pin", pin, "badgeNumber", badge, "role", role, "isManager", "MANAGER".equals(role)));
        assertThat(res.status()).as(String.valueOf(res.body())).isEqualTo(200);
        return id(res.body());
    }

    private UUID terminal() {
        var registered = api.call("POST", "/v1/pos/terminals/register", owner, null, Map.ofEntries(
                Map.entry("merchantId", merchant), Map.entry("branchId", branch),
                Map.entry("serialNumber", "STAFF-" + UUID.randomUUID()), Map.entry("model", "Test till"),
                Map.entry("city", "Accra"), Map.entry("region", "Greater Accra"), Map.entry("country", "GH"),
                Map.entry("connectionType", "NETWORK"), Map.entry("manufacturer", "Test fixtures only"),
                Map.entry("manufactureYear", 2026), Map.entry("deviceName", "Staff till")));
        assertThat(registered.status()).as(String.valueOf(registered.body())).isEqualTo(200);
        return id(registered.body());
    }

    private String member(String name, String role) {
        String subject = name + "-" + s + "@chop.example";
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + subject, owner, null,
                Map.of("role", role, "branchId", branch.toString())).status()).isEqualTo(200);
        return api.token(subject);
    }

    private static UUID id(tools.jackson.databind.JsonNode body) { return UUID.fromString(body.get("id").asString()); }
}
