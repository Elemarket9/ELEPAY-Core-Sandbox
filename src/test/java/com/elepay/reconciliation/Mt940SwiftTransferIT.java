package com.elepay.reconciliation;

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

/** SWIFT transfer lines (S-type codes) in an MT940 statement parse (debug 2026-12-21). */
class Mt940SwiftTransferIT extends PostgresTestBase {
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

    /** a valid SWIFT MT940 line with an S-type code (S103) is read as a parse error, so the upload is refused. */
    @Test void mt940AcceptsSwiftTransferTransactionType() {
        var parsed = mt940.parse("""
                :20:GCB-STAT-20261221
                :25:1010001234567
                :28C:00046/001
                :60F:C261221GHS10000,00
                :61:2612211221C250,00S103NONREF//TX-REF-S103
                :86:SWIFT TRANSFER IN
                :62F:C261221GHS10250,00
                -
                """);
        assertThat(parsed.lines()).hasSize(1);
        assertThat(parsed.lines().get(0).transactionTypeCode()).as("S103 line").isNotEqualTo("ERR");
    }
}
