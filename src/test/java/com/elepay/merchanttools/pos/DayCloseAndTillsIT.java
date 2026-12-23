package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.merchanttools.inventory.ProductCatalogService;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Restaurant audit 2026-12-20: day close stays with managers, cash is counted on the day it moved, tills retire. */
class DayCloseAndTillsIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired ProductCatalogService catalog;
    @Autowired PosCashierService cashiers;
    @Autowired JdbcClient db;

    private TestApi api;
    private String owner;
    private UUID merchant;
    private UUID branch;
    private UUID jollof;
    private String s;

    @BeforeEach
    void restaurant() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        owner = api.token("owner-" + s);
        merchant = id(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Day Close " + s,
                "tradingName", "Day Close " + s, "kind", "merchant", "contactPhone", "0241234567")).body());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        branch = id(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", "Osu")).body());
        var menu = catalog.createCategory(merchant, "Menu");
        var product = catalog.createProduct(merchant, menu.id(), "Jollof", null, null);
        jollof = catalog.createVariant(merchant, product.id(), "J-" + s, null, "Standard", "{}", 100L, 5000L, false).id();
    }

    @Test
    void theCountingCashierNeitherChoosesTheToleranceNorReplacesASignedOffDay() {
        String cashier = member("kwame", "cashier");
        var ownTolerance = api.call("POST", "/v1/pos/reconciliations", cashier, null, Map.of("merchantId", merchant,
                "declared", Map.of("CASH", 9000), "tolerancePesewas", 10000));
        assertThat(ownTolerance.status()).isEqualTo(403);
        assertThat(ownTolerance.body().get("code").asString()).isEqualTo("tolerance_needs_manager");

        var signedOff = api.call("POST", "/v1/pos/reconciliations", owner, null,
                Map.of("merchantId", merchant, "branchId", branch, "declared", Map.of("CASH", 0)));
        assertThat(signedOff.body().get("status").asString()).isEqualTo("MATCHED");
        var replaced = api.call("POST", "/v1/pos/reconciliations", cashier, null,
                Map.of("merchantId", merchant, "declared", Map.of("CASH", 0)));
        assertThat(replaced.status()).isEqualTo(409);
        assertThat(replaced.body().get("code").asString()).isEqualTo("reconciled_day_needs_manager");
        assertThat(api.call("POST", "/v1/pos/reconciliations", owner, null, Map.of("merchantId", merchant,
                "branchId", branch, "declared", Map.of("CASH", 50), "tolerancePesewas", 100)).body().get("status").asString())
                .as("an owner may correct the day and set a tolerance").isEqualTo("MATCHED");
    }

    @Test
    void cashGivenBackLeavesAnOpenDrawerAndIsCountedOnTheDayItLeft() {
        UUID terminal = terminal("CASH-" + UUID.randomUUID());
        UUID ama = cashiers.registerCashier(merchant, "Ama", "1357", "A-" + s).id();
        cashiers.registerCashier(merchant, "Boss", "4826", "M-" + s, "MANAGER", true);
        var shift = cashiers.openShift(terminal, ama, merchant, 10000, null);
        UUID order = order(terminal, ama);
        assertThat(api.call("POST", "/v1/pos/orders/" + order + "/payments", owner, "cash-" + s,
                Map.of("tenderType", "CASH", "amountPesewas", 2000)).status()).isEqualTo(200);
        // The cash came in yesterday (Accra business day) and was counted then.
        LocalDate yesterday = LocalDate.now(ZoneId.of("Africa/Accra")).minusDays(1);
        db.sql("UPDATE pos_tender_payment SET created_at = :at WHERE order_id = :o")
                .param("at", yesterday.atTime(12, 0).atZone(ZoneId.of("Africa/Accra")).toOffsetDateTime())
                .param("o", order).update();
        cashiers.closeShift(shift.id(), 12000, null);

        var noDrawer = voidWithRefund(order);
        assertThat(noDrawer.status()).isEqualTo(409);
        assertThat(noDrawer.body().get("code").asString()).isEqualTo("shift_required");
        var next = cashiers.openShift(terminal, ama, merchant, 5000, null);
        assertThat(voidWithRefund(order).status()).isEqualTo(200);
        assertThat(cashiers.getShift(next.id()).orElseThrow().expectedCashPesewas()).isEqualTo(3000);

        var dayOne = api.call("POST", "/v1/pos/reconciliations", owner, null, Map.of("merchantId", merchant,
                "branchId", branch, "businessDate", yesterday.toString(), "declared", Map.of("CASH", 2000)));
        assertThat(dayOne.body().get("status").asString()).as("yesterday's cash stays yesterday's: " + dayOne.body())
                .isEqualTo("MATCHED");
        cashiers.closeShift(next.id(), 3000, null);
        var dayTwo = api.call("POST", "/v1/pos/reconciliations", owner, null, Map.of("merchantId", merchant,
                "branchId", branch, "declared", Map.of("CASH", 0)));
        assertThat(dayTwo.body().get("recordedTotalPesewas").asLong()).as(String.valueOf(dayTwo.body())).isEqualTo(-2000);
    }

    @Test
    void aDayClosesOnlyOnceItsDrawersAreCountedAndShowsMoneyThatMovedAfterSignOff() {
        UUID terminal = terminal("CLOSE-" + UUID.randomUUID());
        UUID ama = cashiers.registerCashier(merchant, "Ama", "1357", "A-" + s).id();
        cashiers.registerCashier(merchant, "Boss", "4826", "M-" + s, "MANAGER", true);
        var shift = cashiers.openShift(terminal, ama, merchant, 0, null);
        UUID order = order(terminal, ama);
        assertThat(api.call("POST", "/v1/pos/orders/" + order + "/payments", owner, "cash-" + s,
                Map.of("tenderType", "CASH", "amountPesewas", 3000)).status()).isEqualTo(200);

        var whileOpen = api.call("POST", "/v1/pos/reconciliations", owner, null,
                Map.of("merchantId", merchant, "branchId", branch, "declared", Map.of("CASH", 3000)));
        assertThat(whileOpen.status()).as(String.valueOf(whileOpen.body())).isEqualTo(409);
        assertThat(whileOpen.body().get("code").asString()).isEqualTo("shifts_open");
        assertThat(api.call("POST", "/v1/pos/reconciliations", owner, null,
                Map.of("merchantId", merchant, "declared", Map.of("CASH", 3000))).body().get("code").asString())
                .as("the whole-business close sees the branch's till too").isEqualTo("shifts_open");

        cashiers.closeShift(shift.id(), 3000, null);
        var signedOff = api.call("POST", "/v1/pos/reconciliations", owner, null,
                Map.of("merchantId", merchant, "branchId", branch, "declared", Map.of("CASH", 3000)));
        assertThat(signedOff.status()).as(String.valueOf(signedOff.body())).isEqualTo(200);
        assertThat(signedOff.body().get("status").asString()).isEqualTo("MATCHED");
        assertThat(signedOff.body().get("changedSinceSignOff").asBoolean()).isFalse();

        // After sign-off, a manager reopens a till and gives the cash back for the same day.
        var late = cashiers.openShift(terminal, ama, merchant, 3000, null);
        assertThat(voidWithRefund(order).status()).isEqualTo(200);
        cashiers.closeShift(late.id(), 0, null);
        var listed = api.call("GET", "/v1/pos/reconciliations?merchantId=" + merchant + "&branchId=" + branch,
                owner, null, null).body().get(0);
        assertThat(listed.get("status").asString()).isEqualTo("MATCHED");
        assertThat(listed.get("recordedTotalPesewas").asLong()).isEqualTo(3000);
        assertThat(listed.get("recordedNowTotalPesewas").asLong()).isZero();
        assertThat(listed.get("changedSinceSignOff").asBoolean()).as("the signed-off day is shown as stale").isTrue();

        var recount = api.call("POST", "/v1/pos/reconciliations", owner, null,
                Map.of("merchantId", merchant, "branchId", branch, "declared", Map.of("CASH", 0)));
        assertThat(recount.body().get("status").asString()).isEqualTo("MATCHED");
        assertThat(recount.body().get("revision").asInt()).isEqualTo(2);
        assertThat(recount.body().get("changedSinceSignOff").asBoolean()).isFalse();
    }

    @Test
    void syncedOfflineCashGoesToTheShiftThatWasOpenAtTheSale() {
        UUID terminal = terminal("OFF-" + UUID.randomUUID());
        UUID ama = cashiers.registerCashier(merchant, "Ama", "1357", "A-" + s).id();
        var first = cashiers.openShift(terminal, ama, merchant, 0, null);
        cashiers.closeShift(first.id(), 0, null);
        OffsetDateTime duringFirst = cashiers.getShift(first.id()).orElseThrow().shiftStart().plusNanos(1000);
        var second = cashiers.openShift(terminal, ama, merchant, 0, null);
        assertThat(cashiers.recordOfflineCash(terminal, ama, 700, duringFirst)).isEqualTo(1);
        assertThat(cashiers.getShift(first.id()).orElseThrow().expectedCashPesewas()).isEqualTo(700);
        assertThat(cashiers.getShift(second.id()).orElseThrow().expectedCashPesewas()).isZero();
        UUID stranger = cashiers.registerCashier(merchant, "Esi", "2468", "E-" + s).id();
        assertThat(cashiers.recordOfflineCash(terminal, stranger, 700, duringFirst))
                .as("no shift for this cashier: the caller raises it for review").isZero();
    }

    @Test
    void aTillWithAnExpiredCodeIsRepairedAndALostTillIsRetired() {
        String serial = "TILL-" + UUID.randomUUID();
        UUID terminal = terminal(serial);
        db.sql("UPDATE pos_terminal SET pairing_expires_at = now() - interval '1 minute' WHERE id = :t")
                .param("t", terminal).update();
        assertThat(pair(serial, "000000").status()).isEqualTo(400);
        var fresh = api.call("POST", "/v1/pos/terminals/" + terminal + "/pairing-code", owner, null, null);
        assertThat(fresh.status()).as(String.valueOf(fresh.body())).isEqualTo(200);
        var paired = pair(serial, fresh.body().get("pairingCode").asString());
        assertThat(paired.status()).as(String.valueOf(paired.body())).isEqualTo(200);

        String otherOwner = api.token("other-" + s);
        UUID other = id(api.call("POST", "/v1/merchants", otherOwner, null, Map.of("legalName", "Other " + s,
                "tradingName", "Other " + s, "kind", "merchant", "contactPhone", "0241234567")).body());
        var squat = api.call("POST", "/v1/pos/terminals/register", otherOwner, null, body(other, null, serial));
        assertThat(squat.status()).isEqualTo(409);
        assertThat(squat.body().get("code").asString()).isEqualTo("serial_registered");

        assertThat(api.call("POST", "/v1/pos/terminals/" + terminal + "/retire", owner, null, null).body()
                .get("status").asString()).isEqualTo("REVOKED");
        UUID ama = cashiers.registerCashier(merchant, "Ama", "1357", "A-" + s).id();
        var sale = api.call("POST", "/v1/pos/orders", owner, "o-" + UUID.randomUUID(), orderBody(terminal, ama));
        assertThat(sale.status()).isEqualTo(409);
        assertThat(sale.body().get("code").asString()).isEqualTo("terminal_retired");
        assertThat(api.call("POST", "/v1/pos/terminals/register", owner, null, body(merchant, branch, serial)).status())
                .as("a retired serial can be registered again").isEqualTo(200);
        assertThat(db.sql("SELECT array_agg(action ORDER BY id)::text FROM audit_log WHERE subject = :s")
                .param("s", "pos_terminal:" + terminal).query(String.class).single())
                .contains("pos.terminal_registered", "pos.terminal_pairing_code_reissued", "pos.terminal_paired",
                        "pos.terminal_retired");
    }

    private TestApi.Response voidWithRefund(UUID order) {
        return api.call("POST", "/v1/pos/orders/" + order + "/void", owner, null, Map.of("reason", "Guest left",
                "managerBadgeNumber", "M-" + s, "managerPin", "4826", "refundPayments", true));
    }

    private TestApi.Response pair(String serial, String code) {
        return api.call("POST", "/v1/pos/terminals/pair", owner, null,
                Map.of("serialNumber", serial, "pairingCode", code, "hardwareFingerprint", "fp-" + s));
    }

    private UUID order(UUID terminal, UUID cashier) {
        var created = api.call("POST", "/v1/pos/orders", owner, "o-" + UUID.randomUUID(), orderBody(terminal, cashier));
        assertThat(created.status()).as(String.valueOf(created.body())).isEqualTo(200);
        return id(created.body());
    }

    private Map<String, Object> orderBody(UUID terminal, UUID cashier) {
        return Map.of("merchantId", merchant, "branchId", branch, "terminalId", terminal, "cashierId", cashier,
                "orderType", "TAKEAWAY", "discountPesewas", 0, "taxPesewas", 0, "tipPesewas", 0,
                "items", List.of(Map.of("variantId", jollof, "itemName", "Jollof", "quantity", 1,
                        "unitPricePesewas", 0, "discountPesewas", 0, "taxPesewas", 0)));
    }

    private UUID terminal(String serial) {
        var registered = api.call("POST", "/v1/pos/terminals/register", owner, null, body(merchant, branch, serial));
        assertThat(registered.status()).as(String.valueOf(registered.body())).isEqualTo(200);
        return id(registered.body());
    }

    private static Map<String, Object> body(UUID merchant, UUID branch, String serial) {
        var body = new java.util.HashMap<String, Object>(Map.ofEntries(
                Map.entry("merchantId", merchant), Map.entry("serialNumber", serial), Map.entry("model", "Test till"),
                Map.entry("city", "Accra"), Map.entry("region", "Greater Accra"), Map.entry("country", "GH"),
                Map.entry("connectionType", "NETWORK"), Map.entry("manufacturer", "Test fixtures only"),
                Map.entry("manufactureYear", 2026), Map.entry("deviceName", "Day till")));
        if (branch != null) body.put("branchId", branch);
        return body;
    }

    private String member(String name, String role) {
        String subject = name + "-" + s + "@chop.example";
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + subject, owner, null,
                Map.of("role", role, "branchId", branch.toString())).status()).isEqualTo(200);
        return api.token(subject);
    }

    private static UUID id(tools.jackson.databind.JsonNode body) { return UUID.fromString(body.get("id").asString()); }
}
