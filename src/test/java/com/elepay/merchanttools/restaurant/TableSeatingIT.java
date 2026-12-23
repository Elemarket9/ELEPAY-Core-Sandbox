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

/** Restaurant audit 2026-12-20: one open bill per table, and a voided bill gives its table back. */
class TableSeatingIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired ProductCatalogService catalog;
    @Autowired RestaurantTableService tables;
    @Autowired PosCashierService cashiers;
    @Autowired JdbcClient db;

    private TestApi api;
    private String owner;
    private String ama;
    private UUID merchant;
    private UUID branch;
    private UUID floor;
    private UUID table;
    private UUID jollof;
    private UUID drink;
    private String s;

    @BeforeEach
    void restaurant() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        owner = api.token("owner-" + s);
        merchant = id(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Table Bar " + s,
                "tradingName", "Table Bar " + s, "kind", "merchant", "contactPhone", "0241234567")).body());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        branch = id(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", "Osu")).body());
        String subject = "ama-" + s + "@chop.example";
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + subject, owner, null,
                Map.of("role", "waiter", "branchId", branch.toString())).status()).isEqualTo(200);
        ama = api.token(subject);
        floor = tables.createFloorPlan(merchant, "Hall", "{}").id();
        table = tables.createTable(merchant, floor, "T1", 4, branch).id();
        var menu = catalog.createCategory(merchant, "Menu");
        jollof = dish(menu.id(), "Jollof", 5000);
        drink = dish(menu.id(), "Sobolo", 1000);
        cashiers.registerCashier(merchant, "Boss", "4826", "MGR-" + s, "MANAGER", true);
    }

    @Test
    void aBillSitsAtOneFreeTableAndOnlyWhileOpen() {
        UUID order = send(jollof);
        UUID t2 = tables.createTable(merchant, floor, "T2", 2, branch).id();
        assertThat(seat(t2, order).body().get("code").asString()).isEqualTo("order_already_seated");
        assertThat(seat(table, order).status()).as("seating a bill at its own table again is harmless").isEqualTo(200);

        UUID t3 = tables.createTable(merchant, floor, "T3", 2, branch).id();
        db.sql("UPDATE restaurant_table SET status = 'DIRTY' WHERE id = :t").param("t", t3).update();
        UUID t4 = tables.createTable(merchant, floor, "T4", 2, branch).id();
        assertThat(api.call("POST", "/v1/pos/orders/" + order + "/void", owner, null, Map.of("reason", "Walked out",
                "managerBadgeNumber", "MGR-" + s, "managerPin", "4826")).status()).isEqualTo(200);
        assertThat(seat(t3, order).body().get("code").asString()).isEqualTo("table_in_use");
        assertThat(seat(t4, order).body().get("code").asString()).isEqualTo("order_not_open");
        assertThat(db.sql("SELECT count(*) FROM audit_log WHERE action = 'restaurant.table_seated' AND details->>'orderId' = :o")
                .param("o", order.toString()).query(Long.class).single()).isZero();
    }

    @Test
    void voidingADineInBillAtTheTillFreesTheTable() {
        UUID order = send(jollof);
        var voided = api.call("POST", "/v1/pos/orders/" + order + "/void", owner, null, Map.of("reason", "Guest left",
                "managerBadgeNumber", "MGR-" + s, "managerPin", "4826"));
        assertThat(voided.status()).as(String.valueOf(voided.body())).isEqualTo(200);
        var row = db.sql("SELECT status, current_order_id FROM restaurant_table WHERE id = :t").param("t", table).query().singleRow();
        assertThat(row.get("current_order_id")).isNull();
        assertThat(row.get("status")).isEqualTo("AVAILABLE");
        assertThat(send(drink)).as("the next party can sit at T1").isNotNull();
    }

    @Test
    void aPrintedBillIsMarkedOutOfDateWhenADishIsVoided() {
        var sent = api.call("POST", "/v1/restaurant/waiter/" + merchant + "/orders", ama, "o-" + UUID.randomUUID(),
                Map.of("tableId", table, "items", List.of(Map.of("variantId", jollof, "quantity", 1),
                        Map.of("variantId", drink, "quantity", 1))));
        assertThat(sent.status()).as(String.valueOf(sent.body())).isEqualTo(200);
        UUID order = UUID.fromString(sent.body().get("orderId").asString());
        UUID drinkLine = db.sql("SELECT id FROM pos_order_item WHERE order_id = :o AND variant_id = :v")
                .param("o", order).param("v", drink).query(UUID.class).single();
        db.sql("UPDATE restaurant_table SET status = 'BILL_PRINTED' WHERE id = :t").param("t", table).update();
        var voided = api.call("POST", "/v1/pos/orders/" + order + "/items/" + drinkLine + "/void", owner, null,
                Map.of("reason", "Spilled", "managerBadgeNumber", "MGR-" + s, "managerPin", "4826"));
        assertThat(voided.status()).as(String.valueOf(voided.body())).isEqualTo(200);
        assertThat(db.sql("SELECT status FROM restaurant_table WHERE id = :t").param("t", table).query(String.class).single())
                .isEqualTo("OCCUPIED");
    }

    private TestApi.Response seat(UUID at, UUID order) {
        return api.call("POST", "/v1/restaurant/tables/" + at + "/seat?orderId=" + order, owner, null, null);
    }

    private UUID send(UUID variant) {
        var sent = api.call("POST", "/v1/restaurant/waiter/" + merchant + "/orders", ama, "o-" + UUID.randomUUID(),
                Map.of("tableId", table, "items", List.of(Map.of("variantId", variant, "quantity", 1))));
        assertThat(sent.status()).as(String.valueOf(sent.body())).isEqualTo(200);
        return UUID.fromString(sent.body().get("orderId").asString());
    }

    private UUID dish(UUID category, String name, long price) {
        var product = catalog.createProduct(merchant, category, name, null, null);
        return catalog.createVariant(merchant, product.id(), name + "-" + s, null, "Standard", "{}", 100L, price, false).id();
    }

    private static UUID id(tools.jackson.databind.JsonNode body) { return UUID.fromString(body.get("id").asString()); }
}
