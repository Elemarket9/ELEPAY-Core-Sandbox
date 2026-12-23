package com.elepay.merchanttools;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.merchant.MerchantKyb;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Suppliers stay with their merchant; a resent store-credit move happens once (debug 2026-12-21). */
class MerchantToolsIsolationIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired MerchantKyb kyb;
    @Autowired JdbcClient db;
    @Autowired com.elepay.reconciliation.Mt940StatementParser mt940;
    @Autowired com.elepay.identity.KillSwitchService killSwitches;
    TestApi api;
    String s;

    private static final String PDF = Base64.getEncoder().encodeToString(
            "%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF".getBytes(StandardCharsets.US_ASCII));

    @BeforeEach void setUp() {
        kyb.setRequiredForApproval(true);
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach void gateOff() { kyb.setRequiredForApproval(false); }

    private String newMerchant(String ownerToken, String name) {
        var r = api.call("POST", "/v1/merchants", ownerToken, null, Map.of("legalName", name + " Ltd " + s,
                "tradingName", name, "kind", "merchant", "contactPhone", "+233244000111",
                "contactEmail", name.toLowerCase().replace(' ', '.') + s + "@example.com"));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body().path("id").asString();
    }

    /** Builds a limited company KYB file as {@code editor} (owner or admin) and submits it. */
    private void submitKyb(String merchant, String editor) { submitKyb(merchant, editor, editor); }

    private void submitKyb(String merchant, String editor, String submitter) {
        String base = "/v1/merchants/" + merchant + "/kyb";
        Map<String, Object> profile = new HashMap<>(Map.of("businessType", "LIMITED_COMPANY", "registrationNumber", "CS123456789",
                "tin", "C0012345678", "industry", "FOOD_AND_RESTAURANTS", "description", "Packaged jollof and kenkey for offices",
                "digitalAddress", "GA-183-8164", "city", "Accra", "region", "greater accra",
                "expectedMonthlyVolumePesewas", 5_000_000, "averageTicketPesewas", 5_000));
        profile.put("sellsOnline", false);
        assertThat(api.call("PUT", base + "/profile", editor, null, profile).status()).isEqualTo(200);
        var person = api.call("POST", base + "/people", editor, null, Map.of("fullName", "Yaw Asante", "director", true,
                "ownershipBps", 6000, "dateOfBirth", "1985-04-12", "nationality", "GH", "idNumber", "GHA-123456789-7", "pep", false));
        assertThat(person.status()).as(person.body().toString()).isEqualTo(200);
        String personId = person.body().path("people").get(0).path("id").asString();
        for (var doc : new String[][]{{"CERTIFICATE_OF_INCORPORATION", null}, {"COMPANY_EXTRACT", null}, {"PERSON_ID", personId}}) {
            Map<String, Object> body = new HashMap<>(Map.of("documentType", doc[0], "fileName", doc[0].toLowerCase() + ".pdf", "contentBase64", PDF));
            if (doc[1] != null) body.put("personId", doc[1]);
            assertThat(api.call("POST", base + "/documents", editor, null, body).status()).isEqualTo(200);
        }
        var submitted = api.call("POST", base + "/submission", submitter, null, Map.of("termsVersion", MerchantKyb.TERMS_VERSION,
                "acceptTerms", true, "confirmAllOwnersListed", true, "confirmInformationTrue", true));
        assertThat(submitted.body().path("status").asString()).as(submitted.body().toString()).isEqualTo("SUBMITTED");
    }

    /** merchant A can file a bill against merchant B's supplier and read B's supplier record. */
    @Test void merchantCannotBillAnotherMerchantsSupplier() {
        String ownerA = api.token("dbg-a-" + s);
        String ownerB = api.token("dbg-b-" + s);
        String ops = api.token("dbg-ops-" + s, "ops");
        String a = newMerchant(ownerA, "Merchant A");
        String b = newMerchant(ownerB, "Merchant B");
        kyb.setRequiredForApproval(false);
        for (String m : List.of(a, b)) {
            assertThat(api.call("POST", "/v1/ops/merchants/" + m + "/review", ops, null, Map.of("decision", "approve")).status())
                    .isEqualTo(200);
        }
        var supplierOfB = api.call("POST", "/v1/suppliers", ownerB, null, Map.ofEntries(Map.entry("merchantId", b),
                Map.entry("supplierCode", "SUP-B"), Map.entry("name", "B Private Packaging"), Map.entry("paymentTermsDays", 30),
                Map.entry("defaultPaymentMethod", "BANK_TRANSFER"), Map.entry("bankCode", "300312"),
                Map.entry("bankAccountNumber", "1234567890")));
        assertThat(supplierOfB.status()).as(supplierOfB.body().toString()).isEqualTo(200);
        var bill = api.call("POST", "/v1/suppliers/bills", ownerA, null, Map.of("merchantId", a,
                "supplierId", supplierOfB.body().path("id").asString(), "billNumber", "X-1",
                "billDate", LocalDate.now().toString(), "dueDate", LocalDate.now().plusDays(10).toString(), "currency", "GHS",
                "items", List.of(Map.of("description", "Boxes", "quantity", 1, "unitPricePesewas", 1_000))));
        assertThat(bill.body().toString()).as("A learned B's supplier").doesNotContain("B Private Packaging");
        assertThat(bill.status()).isIn(403, 404);
    }

    /** a retried store-credit debit with the same reference takes the money twice. */
    @Test void storeCreditDebitRetryWithSameReferenceIsNotChargedTwice() {
        String owner = api.token("dbg-sv-" + s);
        String merchant = newMerchant(owner, "Credit Shop");
        kyb.setRequiredForApproval(false);
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("dbg-svops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        killSwitches.setModuleEnabled("stored-value", true, "test", "test");
        try {
            String customer = api.call("POST", "/v1/customers", owner, null, Map.of("merchantId", merchant, "fullName", "Kwesi Appiah",
                    "phone", "0245550123")).body().path("id").asString();
            assertThat(api.call("POST", "/v1/customers/" + customer + "/store-credit/credit", owner, null,
                    Map.of("amountPesewas", 10_000, "reference", "RET-1")).status()).isEqualTo(200);
            for (int i = 0; i < 2; i++) {
                api.call("POST", "/v1/customers/" + customer + "/store-credit/debit", owner, null,
                        Map.of("amountPesewas", 5_000, "reference", "ORD-1"));
            }
            assertThat(api.call("GET", "/v1/customers/" + customer + "/store-credit", owner, null, null).body()
                    .path("balancePesewas").asLong()).as("same order reference sent twice").isEqualTo(5_000);
        } finally {
            killSwitches.setModuleEnabled("stored-value", false, "test", "test");
        }
    }
}
