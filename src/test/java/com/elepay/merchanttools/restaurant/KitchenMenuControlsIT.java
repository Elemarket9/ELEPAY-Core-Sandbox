package com.elepay.merchanttools.restaurant;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.merchanttools.inventory.MovementType;
import com.elepay.merchanttools.inventory.ProductCatalogService;
import com.elepay.merchanttools.inventory.StockService;
import com.elepay.merchanttools.inventory.WarehouseService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Restaurant audit 2026-12-20: the kitchen cooks what was charged, once, and a tablet stays in its branch. */
class KitchenMenuControlsIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired ProductCatalogService catalog;
    @Autowired RestaurantTableService tables;
    @Autowired RecipeCostingService recipes;
    @Autowired WarehouseService warehouses;
    @Autowired StockService stock;
    @Autowired JdbcClient db;

    private TestApi api;
    private String owner;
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
        merchant = id(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Kitchen Bar " + s,
                "tradingName", "Kitchen Bar " + s, "kind", "merchant", "contactPhone", "0241234567")).body());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        branch = branch("Osu");
        floor = tables.createFloorPlan(merchant, "Hall", "{}").id();
        table = tables.createTable(merchant, floor, "T1", 4, branch).id();
        var menu = catalog.createCategory(merchant, "Menu");
        jollof = dish(menu.id(), "Jollof", 5000);
        drink = dish(menu.id(), "Sobolo", 1000);
    }

    @Test
    void aTillOrderNamesWhatWasChargedAndOpenPricesAreLogged() {
        var created = api.call("POST", "/v1/pos/orders", owner, "o-" + s, Map.of("merchantId", merchant,
                "branchId", branch, "orderType", "TAKEAWAY", "discountPesewas", 0, "taxPesewas", 0, "tipPesewas", 0,
                "items", List.of(
                        Map.of("variantId", drink, "itemName", "Jollof special", "quantity", 1,
                                "unitPricePesewas", 0, "discountPesewas", 0, "taxPesewas", 0),
                        Map.of("itemName", "Corkage", "quantity", 1, "unitPricePesewas", 500,
                                "discountPesewas", 0, "taxPesewas", 0))));
        assertThat(created.status()).as(String.valueOf(created.body())).isEqualTo(200);
        UUID order = id(created.body());
        assertThat(db.sql("SELECT item_name FROM pos_order_item WHERE order_id = :o AND variant_id IS NOT NULL")
                .param("o", order).query(String.class).single()).isEqualTo("Sobolo");
        assertThat(db.sql("SELECT details->>'itemName' FROM audit_log WHERE action = 'pos.open_price_item' AND subject = :s")
                .param("s", "pos_order:" + order).query(String.class).single()).isEqualTo("Corkage");
    }

    @Test
    void aDishGoesToTheKitchenOnceAndAReferenceBelongsToOneOrder() {
        String ama = member("ama", "waiter", branch);
        UUID order = UUID.fromString(send(ama, jollof, table).get("orderId").asString());
        UUID item = db.sql("SELECT id FROM pos_order_item WHERE order_id = :o").param("o", order).query(UUID.class).single();
        var again = api.call("POST", "/v1/restaurant/kds/tickets", owner, null, Map.of("merchantId", merchant,
                "orderId", order, "tableId", table, "clientRef", "again-" + s,
                "items", List.of(Map.of("orderItemId", item, "itemName", "Jollof", "quantity", 1))));
        assertThat(again.status()).as(String.valueOf(again.body())).isEqualTo(409);
        assertThat(again.body().get("code").asString()).isEqualTo("order_item_already_sent");

        String ticketRef = db.sql("SELECT client_ref FROM restaurant_kds_ticket WHERE order_id = :o")
                .param("o", order).query(String.class).single();
        UUID t2 = tables.createTable(merchant, floor, "T2", 2, branch).id();
        UUID other = UUID.fromString(send(ama, drink, t2).get("orderId").asString());
        UUID otherItem = db.sql("SELECT id FROM pos_order_item WHERE order_id = :o").param("o", other).query(UUID.class).single();
        db.sql("UPDATE restaurant_kds_item SET item_status = 'CANCELLED' WHERE order_item_id = :i").param("i", otherItem).update();
        var stolen = api.call("POST", "/v1/restaurant/kds/tickets", owner, null, Map.of("merchantId", merchant,
                "orderId", other, "clientRef", ticketRef,
                "items", List.of(Map.of("orderItemId", otherItem, "itemName", "Sobolo", "quantity", 1))));
        assertThat(stolen.status()).as(String.valueOf(stolen.body())).isEqualTo(409);
        assertThat(stolen.body().get("code").asString()).isEqualTo("client_ref_in_use");
    }

    @Test
    void recipeStockUsesThePortionsTheRecipeMakes() {
        var menu = catalog.createCategory(merchant, "Stores");
        UUID rice = dish(menu.id(), "Rice (g)", 1);
        UUID store = warehouses.createWarehouse(merchant, branch, "K-" + s, "Kitchen", null).id();
        stock.adjustStock(store, rice, new BigDecimal("1000"), MovementType.RECEIVED, null, "delivery");
        recipes.createRecipe(merchant, jollof, "Jollof pot", new BigDecimal("10"), null,
                List.of(new RecipeCostingService.IngredientInput(rice, new BigDecimal("1000"), "g")));
        recipes.deductRecipeStock(jollof, BigDecimal.ONE, store, UUID.randomUUID());
        assertThat(stock.getOrCreateStock(store, rice).quantityOnHand()).isEqualByComparingTo("900");
        recipes.deductRecipeStock(jollof, new BigDecimal("3"), store, UUID.randomUUID());
        assertThat(stock.getOrCreateStock(store, rice).quantityOnHand()).isEqualByComparingTo("600");
    }

    @Test
    void aKitchenTabletPairedAtOneBranchCannotSeeOrChangeAnotherBranchsTickets() {
        UUID tema = branch("Tema");
        UUID temaTable = tables.createTable(merchant, floor, "X1", 4, tema).id();
        var station = api.call("POST", "/v1/restaurant/kds/stations", owner, null,
                Map.of("merchantId", merchant, "name", "Osu kitchen", "branchId", branch));
        assertThat(station.status()).as(String.valueOf(station.body())).isEqualTo(200);
        String merchantCode = api.call("GET", "/v1/merchants/" + merchant, owner, null, null).body().get("merchantCode").asString();
        String code = api.call("POST", "/v1/restaurant/kds/devices/pairing-codes", owner, null,
                Map.of("merchantId", merchant, "stationId", id(station.body()))).body().get("code").asString();
        var paired = api.call("POST", "/v1/public/kitchen/pair", null, null,
                Map.of("merchantCode", merchantCode, "code", code, "deviceName", "Osu tablet"));
        assertThat(paired.status()).as(String.valueOf(paired.body())).isEqualTo(200);
        String key = paired.body().get("apiKey").asString();

        UUID osuOrder = UUID.fromString(send(member("ama", "waiter", branch), jollof, table).get("orderId").asString());
        UUID temaOrder = UUID.fromString(send(member("kojo", "waiter", tema), jollof, temaTable).get("orderId").asString());
        UUID osuTicket = ticketOf(osuOrder);
        UUID temaTicket = ticketOf(temaOrder);

        String sync = withKey("GET", "/v1/restaurant/kds/sync?merchantId=" + merchant, key, null).body().toString();
        assertThat(sync).contains(osuTicket.toString()).doesNotContain(temaTicket.toString());
        assertThat(withKey("POST", "/v1/restaurant/kds/tickets/" + temaTicket + "/advance", key,
                Map.of("from", "NEW", "actionId", "t-" + s)).status()).isEqualTo(404);
        assertThat(withKey("POST", "/v1/restaurant/kds/tickets/" + osuTicket + "/advance", key,
                Map.of("from", "NEW", "actionId", "o-" + s)).status()).isEqualTo(200);
        assertThat(db.sql("SELECT count(*) FROM audit_log WHERE action IN ('restaurant.kitchen_pairing_code_issued','restaurant.kitchen_device_paired') AND details::text LIKE :m")
                .param("m", "%" + merchant + "%").query(Long.class).single()).isEqualTo(2);
    }

    private UUID ticketOf(UUID order) {
        return db.sql("SELECT id FROM restaurant_kds_ticket WHERE order_id = :o").param("o", order).query(UUID.class).single();
    }

    private TestApi.Response withKey(String method, String path, String key, Object body) {
        return "GET".equals(method)
                ? api.http.get().uri(path).header("X-Elepay-Api-Key", key)
                        .exchange((rq, rs) -> new TestApi.Response(rs.getStatusCode().value(), read(rs.getBody().readAllBytes())))
                : api.http.post().uri(path).header("X-Elepay-Api-Key", key).body(body == null ? Map.of() : body)
                        .exchange((rq, rs) -> new TestApi.Response(rs.getStatusCode().value(), read(rs.getBody().readAllBytes())));
    }

    private static JsonNode read(byte[] bytes) {
        ObjectMapper json = new ObjectMapper();
        return bytes.length == 0 ? json.nullNode() : json.readTree(bytes);
    }

    private JsonNode send(String waiter, UUID variant, UUID at) {
        var sent = api.call("POST", "/v1/restaurant/waiter/" + merchant + "/orders", waiter, "o-" + UUID.randomUUID(),
                Map.of("tableId", at, "items", List.of(Map.of("variantId", variant, "quantity", 1))));
        assertThat(sent.status()).as(String.valueOf(sent.body())).isEqualTo(200);
        return sent.body();
    }

    private UUID branch(String name) {
        return id(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", name)).body());
    }

    private String member(String name, String role, UUID at) {
        String subject = name + "-" + s + "@chop.example";
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + subject, owner, null,
                Map.of("role", role, "branchId", at.toString())).status()).isEqualTo(200);
        return api.token(subject);
    }

    private UUID dish(UUID category, String name, long price) {
        var product = catalog.createProduct(merchant, category, name, null, null);
        return catalog.createVariant(merchant, product.id(), name + "-" + s, null, "Standard", "{}", 100L, price, false).id();
    }

    private static UUID id(JsonNode body) { return UUID.fromString(body.get("id").asString()); }
}
