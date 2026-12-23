package com.elepay.merchanttools.restaurant;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.KitchenDevicePaths;
import com.elepay.identity.RequestSigningFilter;
import com.elepay.merchanttools.pos.PosOrderService;
import com.elepay.merchanttools.pos.PosCashierService;
import com.elepay.merchanttools.pos.PosTerminalService;
import com.elepay.merchanttools.pos.TenderType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

/** A kitchen tablet pairs once with a code and can then only use the kitchen display, nothing else. */
class KitchenPairingIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired KdsService kds;
    @Autowired PosOrderService orders;
    @Autowired PosCashierService cashiers;
    @Autowired PosTerminalService terminals;
    @Autowired RestaurantTableService tables;
    @Autowired KitchenStationService stations;

    TestApi api;
    String owner, ops;
    UUID merchant;
    String merchantCode;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        ops = api.token("ops-" + s, "ops");
        owner = api.token("chef-" + s);
        merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Chop Bar " + s,
                "tradingName", "Chop Bar " + s, "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, Map.of("decision", "approve"));
        merchantCode = api.call("GET", "/v1/merchants/" + merchant, owner, null, null).body().get("merchantCode").asString();
    }

    private String newCode() {
        var r = api.call("POST", "/v1/restaurant/kds/devices/pairing-codes", owner, null, Map.of("merchantId", merchant.toString()));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().get("merchantCode").asString()).isEqualTo(merchantCode);
        return r.body().get("code").asString();
    }

    private TestApi.Response pair(String code) {
        return api.call("POST", "/v1/public/kitchen/pair", null, null,
                Map.of("merchantCode", merchantCode, "code", code, "deviceName", "Kitchen tablet"));
    }

    private TestApi.Response withKey(String method, String path, String key, Object body) {
        return switch (method) {
            case "GET" -> api.http.get().uri(path).header("X-Elepay-Api-Key", key)
                    .exchange((rq, rs) -> new TestApi.Response(rs.getStatusCode().value(), read(rs.getBody().readAllBytes())));
            default -> api.http.post().uri(path).header("X-Elepay-Api-Key", key).body(body == null ? Map.of() : body)
                    .exchange((rq, rs) -> new TestApi.Response(rs.getStatusCode().value(), read(rs.getBody().readAllBytes())));
        };
    }

    private static JsonNode read(byte[] bytes) {
        ObjectMapper json = new ObjectMapper();
        return bytes.length == 0 ? json.nullNode() : json.readTree(bytes);
    }

    private UUID ticket() {
        var o = orders.createOrder(merchant, null, null, null, null, List.of(new PosOrderService.OrderItemInput(
                null, "Red Red", BigDecimal.ONE, 2000L, 0L, 0L, "[]", null, "MAIN", null)), 0, 0, 0, "RESTAURANT");
        var item = orders.listOrderItems(o.id()).get(0);
        return kds.createTicket(merchant, o.id(), null, DiningMode.TAKEOUT, "Ama", null,
                List.of(new KdsService.KdsItemInput(item.id(), "Red Red", BigDecimal.ONE, null, null)), null, null).id();
    }

    @Test
    @DisplayName("Pairing gives a kitchen-only credential that works for the kitchen screen and nothing else")
    void pairedDeviceIsLimitedToKitchen() {
        var paired = pair(newCode());
        assertThat(paired.status()).isEqualTo(200);
        String key = paired.body().get("apiKey").asString();
        assertThat(key).startsWith("kd_live_");
        assertThat(paired.body().get("merchantId").asString()).isEqualTo(merchant.toString());

        UUID t = ticket();
        var sync = withKey("GET", "/v1/restaurant/kds/sync?merchantId=" + merchant, key, null);
        assertThat(sync.status()).isEqualTo(200);
        assertThat(sync.body().get("tickets").size()).isEqualTo(1);
        var bump = withKey("POST", "/v1/restaurant/kds/tickets/" + t + "/advance", key, Map.of("from", "NEW", "actionId", "tab-1"));
        assertThat(bump.status()).isEqualTo(200);
        assertThat(bump.body().get("applied").asBoolean()).isTrue();

        // Everything outside the kitchen display is refused at the gateway.
        assertThat(withKey("GET", "/v1/merchants", key, null).status()).isEqualTo(403);
        assertThat(withKey("GET", "/v1/merchants/" + merchant + "/transactions", key, null).status()).isEqualTo(403);
        assertThat(withKey("POST", "/v1/merchants/" + merchant + "/checkouts", key, Map.of()).status()).isEqualTo(403);
        assertThat(withKey("POST", "/v1/restaurant/kds/stations", key, Map.of("merchantId", merchant.toString(), "name", "X")).status())
                .isEqualTo(403);
        assertThat(withKey("POST", "/v1/restaurant/kds/devices/pairing-codes", key, Map.of("merchantId", merchant.toString())).status())
                .isEqualTo(403);

        // And it cannot see another merchant's kitchen.
        String otherOwner = api.token("other-" + UUID.randomUUID().toString().substring(0, 8));
        UUID other = UUID.fromString(api.call("POST", "/v1/merchants", otherOwner, null, Map.of("legalName", "Other",
                "tradingName", "Other", "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        assertThat(withKey("GET", "/v1/restaurant/kds/sync?merchantId=" + other, key, null).status()).isEqualTo(404);
    }

    private UUID createBranch(String name) {
        var response = api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", name));
        assertThat(response.status()).isEqualTo(200);
        return UUID.fromString(response.body().get("id").asString());
    }

    private UUID createStation(UUID branch) {
        var response = api.call("POST", "/v1/restaurant/kds/stations", owner, null, Map.of(
                "merchantId", merchant, "branchId", branch, "name", "Kitchen", "output", "SCREEN", "isDefault", true));
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body().get("branchId").asString()).isEqualTo(branch.toString());
        return UUID.fromString(response.body().get("id").asString());
    }

    private String pairStation(UUID station) {
        var code = api.call("POST", "/v1/restaurant/kds/devices/pairing-codes", owner, null,
                Map.of("merchantId", merchant, "stationId", station));
        assertThat(code.status()).isEqualTo(200);
        var paired = pair(code.body().get("code").asString());
        assertThat(paired.status()).isEqualTo(200);
        assertThat(paired.body().get("stationId").asString()).isEqualTo(station.toString());
        return paired.body().get("apiKey").asString();
    }

    private UUID createBranchTicket(PosOrderService.PosOrder order, UUID table, String meal) {
        var item = orders.listOrderItems(order.id()).getFirst();
        return kds.createTicket(merchant, order.id(), table, DiningMode.DINE_IN, "Ama", null,
                List.of(new KdsService.KdsItemInput(item.id(), meal, BigDecimal.ONE, null, null)), null, null).id();
    }

    private JsonNode branchSync(String key, UUID station, UUID expectedTicket, UUID expectedFailure) {
        var result = withKey("GET", "/v1/restaurant/kds/sync?merchantId=" + merchant + "&stationId=" + station, key, null);
        assertThat(result.status()).isEqualTo(200);
        var tickets = result.body().get("tickets");
        assertThat(tickets.size()).isEqualTo(1);
        assertThat(tickets.get(0).get("ticket").get("id").asString()).isEqualTo(expectedTicket.toString());
        assertThat(tickets.get(0).get("items").get(0).get("stationId").asString()).isEqualTo(station.toString());
        var failures = result.body().get("printerFailures");
        assertThat(failures.size()).isEqualTo(1);
        assertThat(failures.get(0).get("id").asString()).isEqualTo(expectedFailure.toString());
        return result.body();
    }

    private UUID failedJob(UUID station, UUID ticket) {
        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO restaurant_kds_print_job (id, merchant_id, station_id, ticket_id, kind, content, status)
            VALUES (:id, :m, :s, :t, 'NEW', 'test printer failure', 'FAILED')
            """).param("id", id).param("m", merchant).param("s", station).param("t", ticket).update();
        return id;
    }

    @Test
    @DisplayName("Accra and Kumasi use separate tables, paired kitchen screens, tills and closeouts")
    void twoBranchRestaurantOperatingDay() {
        UUID accra = createBranch("Accra"), kumasi = createBranch("Kumasi");
        UUID stationA = createStation(accra), stationB = createStation(kumasi);
        String screenA = pairStation(stationA), screenB = pairStation(stationB);

        var plan = api.call("POST", "/v1/restaurant/floor-plans", owner, null, Map.of("merchantId", merchant, "name", "Main hall"));
        assertThat(plan.status()).isEqualTo(200);
        String section = plan.body().get("id").asString();
        var tableA = api.call("POST", "/v1/restaurant/tables", owner, null, Map.of(
                "merchantId", merchant, "sectionId", section, "branchId", accra, "tableNumber", "T1", "capacity", 4));
        var tableB = api.call("POST", "/v1/restaurant/tables", owner, null, Map.of(
                "merchantId", merchant, "sectionId", section, "branchId", kumasi, "tableNumber", "T1", "capacity", 4));
        assertThat(tableA.status()).isEqualTo(200);
        assertThat(tableB.status()).isEqualTo(200);
        UUID tA = UUID.fromString(tableA.body().get("id").asString());
        UUID tB = UUID.fromString(tableB.body().get("id").asString());
        assertThat(tA).isNotEqualTo(tB);
        assertThat(api.call("POST", "/v1/restaurant/tables", owner, null, Map.of(
                "merchantId", merchant, "sectionId", section, "branchId", accra, "tableNumber", "T1", "capacity", 4)).status()).isEqualTo(409);
        assertThat(api.call("PUT", "/v1/restaurant/waiter/" + merchant + "/tables/" + tB + "/branch", owner, null,
                Map.of("branchId", accra)).status()).isEqualTo(409);
        var accraTables = api.call("GET", "/v1/restaurant/tables/merchant/" + merchant + "?branchId=" + accra, owner, null, null);
        assertThat(accraTables.status()).isEqualTo(200);
        assertThat(accraTables.body().size()).isEqualTo(1);
        assertThat(accraTables.body().get(0).get("id").asString()).isEqualTo(tA.toString());

        var tillA = terminals.registerTerminal(merchant, accra, "ACCRA-" + UUID.randomUUID(), "Test till");
        var tillB = terminals.registerTerminal(merchant, kumasi, "KUMASI-" + UUID.randomUUID(), "Test till");
        var cashierA = cashiers.registerCashier(merchant, "Accra cashier", "1234", "ACCRA");
        var cashierB = cashiers.registerCashier(merchant, "Kumasi cashier", "5678", "KUMASI");
        var shiftA = cashiers.openShift(tillA.id(), cashierA.id(), merchant, 10000L, null);
        var shiftB = cashiers.openShift(tillB.id(), cashierB.id(), merchant, 20000L, null);
        var orderA = orders.createOrder(merchant, accra, tillA.id(), cashierA.id(), null,
                List.of(new PosOrderService.OrderItemInput(null, "Accra meal", BigDecimal.ONE, 3000L, 0L, 0L, "[]", 1, "MAIN", null)), 0, 0, 0, "DINE_IN");
        var orderB = orders.createOrder(merchant, kumasi, tillB.id(), cashierB.id(), null,
                List.of(new PosOrderService.OrderItemInput(null, "Kumasi meal", BigDecimal.ONE, 4500L, 0L, 0L, "[]", 1, "MAIN", null)), 0, 0, 0, "DINE_IN");
        assertThat(api.call("POST", "/v1/restaurant/tables/" + tA + "/seat?orderId=" + orderA.id(), owner, null, null).status()).isEqualTo(200);
        assertThat(api.call("POST", "/v1/restaurant/tables/" + tB + "/seat?orderId=" + orderB.id(), owner, null, null).status()).isEqualTo(200);
        UUID ticketA = createBranchTicket(orderA, tA, "Accra meal");
        UUID ticketB = createBranchTicket(orderB, tB, "Kumasi meal");
        UUID failA = failedJob(stationA, ticketA), failB = failedJob(stationB, ticketB);
        branchSync(screenA, stationA, ticketA, failA);
        branchSync(screenB, stationB, ticketB, failB);
        var unfiltered = withKey("GET", "/v1/restaurant/kds/sync?merchantId=" + merchant, screenA, null);
        assertThat(unfiltered.status()).isEqualTo(200);
        assertThat(unfiltered.body().get("tickets").size()).isEqualTo(1);
        assertThat(unfiltered.body().get("tickets").get(0).get("ticket").get("id").asString()).isEqualTo(ticketA.toString());
        assertThat(withKey("GET", "/v1/restaurant/kds/sync?merchantId=" + merchant + "&stationId=" + stationB, screenA, null).status()).isEqualTo(404);
        assertThat(withKey("POST", "/v1/restaurant/kds/tickets/" + ticketB + "/advance", screenA,
                Map.of("from", "NEW", "actionId", "cross-branch")).status()).isEqualTo(404);
        assertThat(withKey("POST", "/v1/restaurant/kds/tickets/" + ticketA + "/advance", screenA,
                Map.of("from", "NEW", "actionId", "accra-advance")).status()).isEqualTo(200);
        assertThat(withKey("POST", "/v1/restaurant/kds/tickets/" + ticketB + "/advance", screenB,
                Map.of("from", "NEW", "actionId", "kumasi-advance")).status()).isEqualTo(200);

        orders.addTenderPayment(orderA.id(), TenderType.CASH, 3000L, "ACCRA-CASH");
        orders.addTenderPayment(orderB.id(), TenderType.CASH, 4500L, "KUMASI-CASH");
        assertThat(cashiers.closeShift(shiftA.id(), 13000L, null).cashDiscrepancyPesewas()).isZero();
        assertThat(cashiers.closeShift(shiftB.id(), 24500L, null).cashDiscrepancyPesewas()).isZero();
        String report = "/v1/pos/reports/daily?merchantId=" + merchant;
        var combined = api.call("GET", report, owner, null, null);
        assertThat(combined.status()).isEqualTo(200);
        assertThat(combined.body().get("sales").get("cashCollectedPesewas").asLong()).isEqualTo(7500L);
        assertThat(combined.body().get("shiftCash").get("closedShiftCount").asInt()).isEqualTo(2);
        assertThat(combined.body().get("shiftCash").get("totalCountedCashPesewas").asLong()).isEqualTo(37500L);
        var accraReport = api.call("GET", report + "&branchId=" + accra, owner, null, null);
        var kumasiReport = api.call("GET", report + "&branchId=" + kumasi, owner, null, null);
        assertThat(accraReport.status()).isEqualTo(200);
        assertThat(kumasiReport.status()).isEqualTo(200);
        assertThat(accraReport.body().get("sales").get("cashCollectedPesewas").asLong()).isEqualTo(3000L);
        assertThat(kumasiReport.body().get("sales").get("cashCollectedPesewas").asLong()).isEqualTo(4500L);
        assertThat(accraReport.body().get("shiftCash").get("totalCountedCashPesewas").asLong()).isEqualTo(13000L);
        assertThat(kumasiReport.body().get("shiftCash").get("totalCountedCashPesewas").asLong()).isEqualTo(24500L);
    }

    @Test
    void directKitchenTicketCannotReferenceAnotherBranchOrAnotherTable() {
        UUID accra = createBranch("Accra"), kumasi = createBranch("Kumasi");
        UUID floor = tables.createFloorPlan(merchant, "Hall", "{}").id();
        UUID tableA = tables.createTable(merchant, floor, "T1", 4, accra).id();
        UUID tableB = tables.createTable(merchant, floor, "T1", 4, kumasi).id();
        UUID wrongTable = tables.createTable(merchant, floor, "T2", 4, accra).id();
        var order = orders.createOrder(merchant, accra, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Waakye", BigDecimal.ONE, 3000L,
                        0L, 0L, "[]", 1, "MAIN", "No pepper")), 0, 0, 0, "DINE_IN");
        tables.seatTable(tableA, order.id());
        var item = orders.listOrderItems(order.id()).getFirst();
        var forged = List.of(Map.of("orderItemId", item.id(), "itemName", "Lobster", "quantity", 20,
                "modifiers", "Extra lobster", "course", "DESSERT"));
        String endpoint = "/v1/restaurant/kds/tickets";
        var cross = api.call("POST", endpoint, owner, null, Map.of("merchantId", merchant,
                "orderId", order.id(), "tableId", tableB, "items", forged));
        assertThat(cross.status()).as(String.valueOf(cross.body())).isEqualTo(404);
        var wrong = api.call("POST", endpoint, owner, null, Map.of("merchantId", merchant,
                "orderId", order.id(), "tableId", wrongTable, "items", forged));
        assertThat(wrong.status()).as(String.valueOf(wrong.body())).isEqualTo(409);
        assertThat(db.sql("SELECT count(*) FROM restaurant_kds_ticket WHERE order_id = :o")
                .param("o", order.id()).query(Long.class).single()).isZero();

    }

    @Test
    void directFireUsesAuthoritativeBilledDishAndMarksItSent() {
        UUID accra = createBranch("Accra");
        UUID floor = tables.createFloorPlan(merchant, "Hall", "{}").id();
        UUID tableA = tables.createTable(merchant, floor, "T1", 4, accra).id();
        var order = orders.createOrder(merchant, accra, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Waakye", BigDecimal.ONE, 3000L,
                        0L, 0L, "[]", 1, "MAIN", "No pepper")), 0, 0, 0, "DINE_IN");
        tables.seatTable(tableA, order.id());
        var item = orders.listOrderItems(order.id()).getFirst();
        var forged = List.of(Map.of("orderItemId", item.id(), "itemName", "Lobster", "quantity", 20,
                "modifiers", "Extra lobster", "course", "DESSERT"));
        String endpoint = "/v1/restaurant/kds/tickets";
        var sent = api.call("POST", endpoint, owner, null, Map.of("merchantId", merchant,
                "orderId", order.id(), "clientRef", "direct-fire", "round", Integer.MAX_VALUE, "items", forged));
        assertThat(sent.status()).as(String.valueOf(sent.body())).isEqualTo(200);
        UUID ticket = UUID.fromString(sent.body().get("id").asString());
        assertThat(kds.listTicketItems(ticket)).singleElement().satisfies(dish -> {
            assertThat(dish.itemName()).isEqualTo("Waakye");
            assertThat(dish.quantity()).isEqualByComparingTo(BigDecimal.ONE);
            assertThat(dish.modifiers()).isEqualTo("No pepper");
            assertThat(dish.course()).isEqualTo("MAIN");
        });
        assertThat(sent.body().get("tableId").asString()).isEqualTo(tableA.toString());
        assertThat(sent.body().get("round").asInt()).isEqualTo(1);
        assertThat(kds.nextRoundForOrder(order.id())).isEqualTo(2);
        assertThat(orders.listOrderItems(order.id()).getFirst().sentAt()).isNotNull();
        assertThat(orders.fireUnfiredItemsToKds(order.id(), tableA, null, null)).isEmpty();
        var retry = api.call("POST", endpoint, owner, null, Map.of("merchantId", merchant,
                "orderId", order.id(), "clientRef", "direct-fire", "items", forged));
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.body().get("id").asString()).isEqualTo(ticket.toString());
    }

    @Test
    void stationActionsCannotTargetOtherBranchOrUnrelatedPrinter() {
        UUID accra = createBranch("Accra"), kumasi = createBranch("Kumasi");
        UUID kitchenA = stations.create(merchant, new KitchenStationService.StationInput("Kitchen", accra, true,
                KitchenStationService.Output.BOTH, "tcp://192.168.1.21:9100", 42)).id();
        UUID kitchenB = stations.create(merchant, new KitchenStationService.StationInput("Kitchen", kumasi, true,
                KitchenStationService.Output.BOTH, "tcp://192.168.1.22:9100", 42)).id();
        UUID unrelated = stations.create(merchant, new KitchenStationService.StationInput("Drinks", accra, false,
                KitchenStationService.Output.BOTH, "tcp://192.168.1.23:9100", 42)).id();
        String keyA = pairStation(kitchenA);
        var order = orders.createOrder(merchant, accra, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Waakye", BigDecimal.ONE, 3000L,
                        0L, 0L, "[]", 1, "MAIN", null)), 0, 0, 0, "DINE_IN");
        UUID ticket = createBranchTicket(order, null, "Waakye");
        String endpoint = "/v1/restaurant/kds/tickets/" + ticket;
        assertThat(withKey("POST", endpoint + "/stations/" + kitchenB + "/advance", keyA,
                Map.of("from", "NEW", "actionId", "bad-advance")).status()).isEqualTo(404);
        assertThat(withKey("POST", endpoint + "/reprint?stationId=" + kitchenB, keyA, null).status()).isEqualTo(404);
        assertThat(api.call("POST", endpoint + "/reprint?stationId=" + kitchenB, owner, null, null).status()).isEqualTo(404);
        assertThat(api.call("POST", endpoint + "/reprint?stationId=" + unrelated, owner, null, null).status()).isEqualTo(409);
        assertThat(db.sql("SELECT count(*) FROM restaurant_kds_print_job WHERE ticket_id = :t AND kind = 'REPRINT'")
                .param("t", ticket).query(Long.class).single()).isZero();
        assertThat(withKey("POST", endpoint + "/reprint?stationId=" + kitchenA, keyA, null).status()).isEqualTo(200);
        assertThat(withKey("POST", endpoint + "/stations/" + kitchenA + "/advance", keyA,
                Map.of("from", "NEW", "actionId", "valid-advance")).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("A pairing code works once, and five wrong guesses cancel the open codes")
    void codesAreSingleUseAndGuessingIsCut() {
        String code = newCode();
        assertThat(pair(code).status()).isEqualTo(200);
        assertThat(pair(code).status()).isEqualTo(400);

        String fresh = newCode();
        String wrong = fresh.equals("000000") ? "111111" : "000000";
        for (int i = 0; i < KitchenDeviceService.MAX_FAILED; i++) assertThat(pair(wrong).status()).isEqualTo(400);
        assertThat(pair(fresh).status()).as("right code after too many wrong guesses").isEqualTo(400);
        assertThat(pair(newCode()).status()).as("a new code from the manager works").isEqualTo(200);
    }

    @Test
    @DisplayName("Expired codes are refused")
    void expiredCodeRefused() {
        String code = newCode();
        db.sql("UPDATE restaurant_kitchen_pairing SET expires_at = now() - interval '1 minute' WHERE merchant_id = :m")
                .param("m", merchant).update();
        assertThat(pair(code).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("Revoking a device in the dashboard cuts it off")
    void revokedDeviceIsRefused() {
        var paired = pair(newCode()).body();
        String key = paired.get("apiKey").asString();
        var devices = api.call("GET", "/v1/restaurant/kds/devices/merchant/" + merchant, owner, null, null).body();
        assertThat(devices.size()).isEqualTo(1);
        assertThat(api.call("POST", "/v1/restaurant/kds/devices/" + paired.get("deviceId").asString() + "/revoke?merchantId=" + merchant,
                owner, null, null).status()).isEqualTo(200);
        assertThat(withKey("GET", "/v1/restaurant/kds/sync?merchantId=" + merchant, key, null).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("Kitchen keys cannot be made through the general API key endpoint")
    void genericKeyEndpointRefusesKitchenType() {
        var r = api.call("POST", "/v1/merchants/" + merchant + "/api-keys", owner, null,
                Map.of("label", "sneaky", "scopes", List.of("view"), "keyType", "kitchen"));
        assertThat(r.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("Devices sign their updates with their own secret when the server requires signatures")
    void signedDeviceRequestAccepted() {
        var paired = pair(newCode()).body();
        String key = paired.get("apiKey").asString();
        String secret = paired.get("signingSecret").asString();
        UUID t = ticket();
        String path = "/v1/restaurant/kds/tickets/" + t + "/advance";
        String body = "{\"from\":\"NEW\",\"actionId\":\"signed-1\"}";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = "n-" + UUID.randomUUID();
        String sig = RequestSigningFilter.computeSignatureV2(secret, ts, "POST", path, null, nonce, null, body);
        int ok = api.http.post().uri(path).header("X-Elepay-Api-Key", key).header("X-Elepay-Enforce-Signature", "true")
                .header("X-Elepay-Signature", sig).header("X-Elepay-Signature-Version", "2")
                .header("X-Elepay-Timestamp", ts).header("X-Elepay-Nonce", nonce)
                .header("Content-Type", "application/json").body(body)
                .exchange((rq, rs) -> rs.getStatusCode().value());
        assertThat(ok).isEqualTo(200);
        int forged = api.http.post().uri(path).header("X-Elepay-Api-Key", key).header("X-Elepay-Enforce-Signature", "true")
                .header("X-Elepay-Signature", "00".repeat(32)).header("X-Elepay-Signature-Version", "2")
                .header("X-Elepay-Timestamp", ts).header("X-Elepay-Nonce", "n-" + UUID.randomUUID())
                .header("Content-Type", "application/json").body(body)
                .exchange((rq, rs) -> rs.getStatusCode().value());
        assertThat(forged).isEqualTo(401);
    }

    @Test
    void devicePathRules() {
        String id = UUID.randomUUID().toString();
        assertThat(KitchenDevicePaths.allowed("GET", "/v1/restaurant/kds/sync")).isTrue();
        assertThat(KitchenDevicePaths.allowed("POST", "/v1/restaurant/kds/tickets/" + id + "/advance")).isTrue();
        assertThat(KitchenDevicePaths.allowed("POST", "/v1/restaurant/kds/print-jobs/claim")).isTrue();
        assertThat(KitchenDevicePaths.allowed("GET", "/v1/restaurant/kds/tickets/" + id + "/advance")).isFalse();
        assertThat(KitchenDevicePaths.allowed("POST", "/v1/restaurant/kds/stations")).isFalse();
        assertThat(KitchenDevicePaths.allowed("POST", "/v1/restaurant/kds/tickets")).isFalse();
        assertThat(KitchenDevicePaths.allowed("DELETE", "/v1/restaurant/kds/sync")).isFalse();
        assertThat(KitchenDevicePaths.allowed("GET", "/v1/restaurant/kds/sync/../../merchants")).isFalse();
    }
}
