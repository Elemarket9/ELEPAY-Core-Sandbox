package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;

/** A till order sent with a tax rate keeps the rate, so the tax follows the bill when it changes. */
class PosOrderTaxRateIT extends PostgresTestBase {
    @LocalServerPort int port;
    TestApi api;
    String owner;
    UUID merchant;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        owner = api.token("tax-owner-" + s);
        String ops = api.token("tax-ops-" + s, "ops");
        merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Tax Chop " + s,
                "tradingName", "Tax Chop " + s, "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, Map.of("decision", "approve"));
    }

    private static Map<String, Object> item(String name, long price) {
        return Map.of("itemName", name, "quantity", 1, "unitPricePesewas", price, "discountPesewas", 0, "taxPesewas", 0);
    }

    @Test
    void taxIsWorkedOutFromTheRateAndRecalculatedForAnAddedRound() {
        var created = api.call("POST", "/v1/pos/orders", owner, UUID.randomUUID().toString(), Map.of(
                "merchantId", merchant, "orderType", "TAKEAWAY", "tipPesewas", 0, "discountPesewas", 0,
                "taxPesewas", 999, "taxBps", 1500, "items", List.of(item("Banku", 10_000))));
        assertThat(created.status()).as(String.valueOf(created.body())).isEqualTo(200);
        JsonNode order = created.body();
        assertThat(order.get("taxPesewas").asLong()).isEqualTo(1_500);
        assertThat(order.get("totalPesewas").asLong()).isEqualTo(11_500);

        var added = api.call("POST", "/v1/pos/orders/" + order.get("id").asString() + "/items", owner,
                UUID.randomUUID().toString(), Map.of("items", List.of(item("Tilapia", 4_000))));
        assertThat(added.status()).as(String.valueOf(added.body())).isEqualTo(200);
        assertThat(added.body().get("taxPesewas").asLong()).isEqualTo(2_100);
        assertThat(added.body().get("totalPesewas").asLong()).isEqualTo(16_100);
    }

    @Test
    void anOutOfRangeRateIsRefused() {
        var res = api.call("POST", "/v1/pos/orders", owner, UUID.randomUUID().toString(), Map.of(
                "merchantId", merchant, "orderType", "TAKEAWAY", "tipPesewas", 0, "discountPesewas", 0,
                "taxPesewas", 0, "taxBps", 9000, "items", List.of(item("Banku", 10_000))));
        assertThat(res.status()).isEqualTo(400);
        assertThat(res.body().get("code").asString()).isEqualTo("invalid_tax_rate");
    }
}
