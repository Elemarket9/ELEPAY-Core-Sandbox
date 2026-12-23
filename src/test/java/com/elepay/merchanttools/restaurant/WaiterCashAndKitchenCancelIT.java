package com.elepay.merchanttools.restaurant;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.merchanttools.inventory.ProductCatalogService;
import com.elepay.merchanttools.pos.PosCashierService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Restaurant audit 2026-12-20, decided by the owner: cash for a table bill lands in a cashier's drawer, and a dish
 * the kitchen cancelled without a manager holds the bill until a manager takes it off.
 */
class WaiterCashAndKitchenCancelIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired ProductCatalogService catalog;
    @Autowired RestaurantTableService tables;
    @Autowired PosCashierService cashiers;
    @Autowired JdbcClient db;

    private TestApi api;
    private String owner;
    private String ama;
    private String cashier;
    private UUID merchant;
    private UUID branch;
    private UUID table;
    private UUID jollof;
    private UUID drink;
    private UUID terminal;
    private UUID kofi;
    private String s;

    @BeforeEach
    void restaurant() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        owner = api.token("owner-" + s);
        merchant = id(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Cash Bar " + s,
                "tradingName", "Cash Bar " + s, "kind", "merchant", "contactPhone", "0241234567")).body());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        branch = id(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", "Osu")).body());
        ama = member("ama", "waiter");
        cashier = member("esi", "cashier");
        table = tables.createTable(merchant, tables.createFloorPlan(merchant, "Hall", "{}").id(), "T1", 4, branch).id();
        var menu = catalog.createCategory(merchant, "Menu");
        jollof = dish(menu.id(), "Jollof", 5000);
        drink = dish(menu.id(), "Sobolo", 1000);
        cashiers.registerCashier(merchant, "Boss", "4826", "MGR-" + s, "MANAGER", true);
        kofi = cashiers.registerCashier(merchant, "Kofi", "1357", "K-" + s).id();
        terminal = pairedTerminal();
    }

    @Test
    void cashForATableBillIsTakenAtATillAndLandsInTheDrawer() {
        UUID order = UUID.fromString(send(jollof).get("orderId").asString());
        var noTill = api.call("POST", "/v1/pos/orders/" + order + "/payments", cashier, "cash-" + s,
                Map.of("tenderType", "CASH", "amountPesewas", 5000));
        assertThat(noTill.status()).isEqualTo(409);
        assertThat(noTill.body().get("code").asString()).isEqualTo("till_required");

        var shift = cashiers.openShift(terminal, kofi, merchant, 1000, null);
        var paid = registerCash(order, 5000);
        assertThat(paid.status()).as(String.valueOf(paid.body())).isEqualTo(200);
        assertThat(paid.body().get("status").asString()).isEqualTo("PAID");
        assertThat(cashiers.getShift(shift.id()).orElseThrow().expectedCashPesewas()).isEqualTo(6000);
    }

    @Test
    void aKitchenCancelWithoutAManagerHoldsTheBillUntilAManagerTakesTheDishOff() {
        cashiers.openShift(terminal, kofi, merchant, 0, null);
        UUID order = UUID.fromString(send(jollof).get("orderId").asString());
        var round2 = api.call("POST", "/v1/restaurant/waiter/" + merchant + "/orders/" + order + "/items", ama, "add-" + s,
                Map.of("items", List.of(Map.of("variantId", drink, "quantity", 1)))).body();
        var cancelled = api.call("POST", "/v1/restaurant/kds/tickets/" + round2.get("ticketId").asString() + "/cancel",
                cashier, null, Map.of("actionId", "c-" + s, "reason", "Sobolo finished"));
        assertThat(cancelled.status()).as(String.valueOf(cancelled.body())).isEqualTo(200);
        assertThat(db.sql("SELECT count(*) FROM ops_item WHERE kind = 'kitchen_cancel_needs_manager' AND subject LIKE :s")
                .param("s", "pos_order:" + order + "%").query(Long.class).single()).isEqualTo(1);

        var held = registerCash(order, 6000);
        assertThat(held.status()).isEqualTo(409);
        assertThat(held.body().get("code").asString()).isEqualTo("kitchen_cancel_needs_manager");

        UUID drinkLine = db.sql("SELECT id FROM pos_order_item WHERE order_id = :o AND variant_id = :v")
                .param("o", order).param("v", drink).query(UUID.class).single();
        assertThat(api.call("POST", "/v1/pos/orders/" + order + "/items/" + drinkLine + "/void", owner, null,
                Map.of("reason", "Kitchen ran out", "managerBadgeNumber", "MGR-" + s, "managerPin", "4826")).status())
                .isEqualTo(200);
        var paid = registerCash(order, 5000);
        assertThat(paid.status()).as(String.valueOf(paid.body())).isEqualTo(200);
        assertThat(paid.body().get("totalPesewas").asLong()).as("the guest pays for the jollof only").isEqualTo(5000);
    }

    private TestApi.Response registerCash(UUID order, long amount) {
        return api.call("POST", "/v1/pos/orders/" + order + "/register-cash", cashier, "rc-" + UUID.randomUUID(),
                Map.of("terminalId", terminal, "cashierId", kofi, "amountPesewas", amount));
    }

    private UUID pairedTerminal() {
        String serial = "CASH-" + UUID.randomUUID();
        var registered = api.call("POST", "/v1/pos/terminals/register", owner, null, Map.ofEntries(
                Map.entry("merchantId", merchant), Map.entry("branchId", branch), Map.entry("serialNumber", serial),
                Map.entry("model", "Test till"), Map.entry("city", "Accra"), Map.entry("region", "Greater Accra"),
                Map.entry("country", "GH"), Map.entry("connectionType", "NETWORK"),
                Map.entry("manufacturer", "Test fixtures only"), Map.entry("manufactureYear", 2026),
                Map.entry("deviceName", "Cash till")));
        assertThat(registered.status()).as(String.valueOf(registered.body())).isEqualTo(200);
        var paired = api.call("POST", "/v1/pos/terminals/pair", owner, null, Map.of("serialNumber", serial,
                "pairingCode", registered.body().get("pairingCode").asString(), "hardwareFingerprint", "fp-" + s));
        assertThat(paired.status()).as(String.valueOf(paired.body())).isEqualTo(200);
        return id(registered.body());
    }

    private tools.jackson.databind.JsonNode send(UUID variant) {
        var sent = api.call("POST", "/v1/restaurant/waiter/" + merchant + "/orders", ama, "o-" + UUID.randomUUID(),
                Map.of("tableId", table, "items", List.of(Map.of("variantId", variant, "quantity", 1))));
        assertThat(sent.status()).as(String.valueOf(sent.body())).isEqualTo(200);
        return sent.body();
    }

    private String member(String name, String role) {
        String subject = name + "-" + s + "@chop.example";
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + subject, owner, null,
                Map.of("role", role, "branchId", branch.toString())).status()).isEqualTo(200);
        return api.token(subject);
    }

    private UUID dish(UUID category, String name, long price) {
        var product = catalog.createProduct(merchant, category, name, null, null);
        return catalog.createVariant(merchant, product.id(), name + "-" + s, null, "Standard", "{}", 100L, price, false).id();
    }

    private static UUID id(tools.jackson.databind.JsonNode body) { return UUID.fromString(body.get("id").asString()); }
}
