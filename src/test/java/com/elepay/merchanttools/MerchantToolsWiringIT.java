package com.elepay.merchanttools;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.KillSwitchService;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Coupons, receivables/payables ageing, suppliers and (behind the stored-value switch) gift cards and store credit. */
class MerchantToolsWiringIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired KillSwitchService killSwitches;
    TestApi api;
    String owner;
    UUID merchant;

    @BeforeEach void setUp() {
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        owner = api.token("tools-" + s);
        var created = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Tools " + s, "tradingName", "Tools " + s,
                "kind", "merchant", "contactPhone", TestApi.uniquePhone()));
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        merchant = UUID.fromString(created.body().path("id").asString());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("tools-ops-" + s, "ops"), null,
                Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 24)).status()).isEqualTo(200);
        killSwitches.setModuleEnabled("stored-value", false, "test", "test");
    }

    @AfterEach void tearDown() { killSwitches.setModuleEnabled("stored-value", false, "test", "test"); }

    @Test void couponsAreCreatedRedeemedAndDeactivated() {
        var created = api.call("POST", "/v1/coupons", owner, null, Map.of("merchantId", merchant, "code", "save10",
                "discountType", "PERCENTAGE", "discountValue", 1000, "minOrderPesewas", 5_000, "maxDiscountPesewas", 2_000,
                "usageLimit", 2, "expiresAt", OffsetDateTime.now().plusDays(7).toString()));
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        assertThat(created.body().path("code").asString()).isEqualTo("SAVE10");
        var dup = api.call("POST", "/v1/coupons", owner, null, Map.of("merchantId", merchant, "code", "SAVE10",
                "discountType", "PERCENTAGE", "discountValue", 500, "expiresAt", OffsetDateTime.now().plusDays(1).toString()));
        assertThat(dup.status()).as(dup.body().toString()).isEqualTo(409);
        assertThat(api.call("POST", "/v1/coupons", owner, null, Map.of("merchantId", merchant, "code", "TOOBIG",
                "discountType", "PERCENTAGE", "discountValue", 10_001, "expiresAt", OffsetDateTime.now().plusDays(1).toString()))
                .status()).isEqualTo(400);

        // 10% of GHS 300 = GHS 30, capped at GHS 20.
        var redeemed = api.call("POST", "/v1/coupons/merchant/" + merchant + "/redeem", owner, null,
                Map.of("code", "save10", "orderAmountPesewas", 30_000));
        assertThat(redeemed.body().path("isValid").asBoolean()).as(redeemed.body().toString()).isTrue();
        assertThat(redeemed.body().path("discountPesewas").asLong()).isEqualTo(2_000);
        assertThat(redeemed.body().path("finalOrderAmountPesewas").asLong()).isEqualTo(28_000);
        assertThat(api.call("POST", "/v1/coupons/merchant/" + merchant + "/redeem", owner, null,
                Map.of("code", "SAVE10", "orderAmountPesewas", 1_000)).body().path("isValid").asBoolean())
                .as("below the minimum order").isFalse();

        var list = api.call("GET", "/v1/coupons/merchant/" + merchant, owner, null, null);
        assertThat(list.body().get(0).path("timesUsed").asInt()).isEqualTo(1);
        String id = list.body().get(0).path("id").asString();
        assertThat(api.call("POST", "/v1/coupons/" + id + "/deactivate", owner, null, null).status()).isEqualTo(200);
        assertThat(api.call("POST", "/v1/coupons/merchant/" + merchant + "/redeem", owner, null,
                Map.of("code", "SAVE10", "orderAmountPesewas", 30_000)).body().path("isValid").asBoolean()).isFalse();
        // Another person's token cannot touch this merchant's coupons.
        assertThat(api.call("GET", "/v1/coupons/merchant/" + merchant, api.token("stranger-" + UUID.randomUUID()), null, null)
                .status()).isIn(403, 404);
    }

    @Test void suppliersBillsPaymentRunAndAgeing() {
        var supplier = api.call("POST", "/v1/suppliers", owner, null, Map.ofEntries(Map.entry("merchantId", merchant),
                Map.entry("supplierCode", "SUP-1"), Map.entry("name", "Accra Packaging Ltd"), Map.entry("paymentTermsDays", 30),
                Map.entry("defaultPaymentMethod", "BANK_TRANSFER"), Map.entry("bankCode", "300312"),
                Map.entry("bankAccountNumber", "1234567890")));
        assertThat(supplier.status()).as(supplier.body().toString()).isEqualTo(200);
        String supplierId = supplier.body().path("id").asString();
        assertThat(api.call("GET", "/v1/suppliers/merchant/" + merchant, owner, null, null).body().get(0).path("name").asString())
                .isEqualTo("Accra Packaging Ltd");

        var bill = api.call("POST", "/v1/suppliers/bills", owner, null, Map.of("merchantId", merchant, "supplierId", supplierId,
                "billNumber", "INV-77", "billDate", LocalDate.now().minusDays(40).toString(),
                "dueDate", LocalDate.now().minusDays(10).toString(), "currency", "GHS",
                "items", List.of(Map.of("description", "Boxes", "quantity", 10, "unitPricePesewas", 1_500))));
        assertThat(bill.status()).as(bill.body().toString()).isEqualTo(200);
        String billId = bill.body().path("billId").isMissingNode() ? bill.body().path("id").asString() : bill.body().path("billId").asString();
        var approved = api.call("POST", "/v1/suppliers/bills/" + billId + "/approve", owner, null, null);
        assertThat(approved.status()).as(approved.body().toString()).isEqualTo(200);
        assertThat(api.call("POST", "/v1/suppliers/merchant/" + merchant + "/payment-runs", owner, null, null).status())
                .isEqualTo(200);
        assertThat(api.call("GET", "/v1/suppliers/merchant/" + merchant + "/bills", owner, null, null).body().size()).isEqualTo(1);

        assertThat(api.call("GET", "/v1/accounting/merchant/" + merchant + "/payables-aging", owner, null, null).status())
                .isEqualTo(200);
        assertThat(api.call("GET", "/v1/accounting/merchant/" + merchant + "/receivables-aging", owner, null, null).status())
                .isEqualTo(200);
    }

    @Test void storedValueIsOffUntilTheLicensedSwitchIsOnAndThePinLockoutSurvivesTheApi() {
        Map<String, Object> issue = Map.of("cardCode", "GC-" + UUID.randomUUID().toString().substring(0, 8), "pin", "4829",
                "amountPesewas", 10_000, "recipientName", "Efua Owusu");
        // The route gate answers before the controller while the switch is off.
        assertThat(api.call("POST", "/v1/gift-cards/merchant/" + merchant, owner, null, issue).status()).isIn(403, 404);

        killSwitches.setModuleEnabled("stored-value", true, "test", "test");
        var card = api.call("POST", "/v1/gift-cards/merchant/" + merchant, owner, null, issue);
        assertThat(card.status()).as(card.body().toString()).isEqualTo(200);
        assertThat(card.body().toString()).doesNotContain("4829");
        String code = (String) issue.get("cardCode");
        var spent = api.call("POST", "/v1/gift-cards/merchant/" + merchant + "/redeem", owner, null,
                Map.of("cardCode", code, "pin", "4829", "amountPesewas", 2_500));
        assertThat(spent.body().path("remainingBalancePesewas").asLong()).as(spent.body().toString()).isEqualTo(7_500);

        // Five wrong PINs through the API lock the card even for the right PIN.
        for (int i = 0; i < 5; i++) {
            int status = api.call("POST", "/v1/gift-cards/merchant/" + merchant + "/redeem", owner, null,
                    Map.of("cardCode", code, "pin", "0000", "amountPesewas", 100)).status();
            assertThat(status).isIn(400, 423);
        }
        assertThat(api.call("POST", "/v1/gift-cards/merchant/" + merchant + "/redeem", owner, null,
                Map.of("cardCode", code, "pin", "4829", "amountPesewas", 100)).status()).isEqualTo(423);

        String customer = api.call("POST", "/v1/customers", owner, null, Map.of("merchantId", merchant, "fullName", "Kwesi Appiah",
                "phone", "0245550123")).body().path("id").asString();
        assertThat(api.call("POST", "/v1/customers/" + customer + "/store-credit/credit", owner, null,
                Map.of("amountPesewas", 5_000, "reference", "RET-1")).status()).isEqualTo(200);
        assertThat(api.call("POST", "/v1/customers/" + customer + "/store-credit/debit", owner, null,
                Map.of("amountPesewas", 2_000, "reference", "SALE-9")).status()).isEqualTo(200);
        assertThat(api.call("GET", "/v1/customers/" + customer + "/store-credit", owner, null, null).body()
                .path("balancePesewas").asLong()).isEqualTo(3_000);

        killSwitches.setModuleEnabled("stored-value", false, "test", "test");
        assertThat(api.call("GET", "/v1/customers/" + customer + "/store-credit", owner, null, null).status()).isIn(403, 404);
    }
}
