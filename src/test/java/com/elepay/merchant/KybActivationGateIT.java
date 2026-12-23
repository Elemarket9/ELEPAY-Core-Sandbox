package com.elepay.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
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

/** KYB cannot be skipped, read by cashiers, or reviewed by the business's own people (debug 2026-12-21). */
class KybActivationGateIT extends PostgresTestBase {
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

    /** suspending (or rejecting) a new merchant first turns approval into a fee change that never checks KYB. */
    @Test void merchantCannotBeActivatedWithoutKybBySuspendingFirst() {
        String owner = api.token("dbg-owner-" + s);
        String merchant = newMerchant(owner, "No Papers Trading");
        String officer = api.token("dbg-officer-" + s, "onboarding_officer");
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", officer, null,
                Map.of("decision", "approve")).status()).as("no KYB file: direct approval is refused").isEqualTo(409);

        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", officer, null,
                Map.of("decision", "suspend")).status()).isEqualTo(200);
        var held = api.call("POST", "/v1/ops/merchants/" + merchant + "/review", officer, null, Map.of("decision", "approve"));
        if (held.status() == 202) {
            String detail = held.body().get("detail").asString();
            UUID proposal = UUID.fromString(detail.substring(detail.lastIndexOf(' ') + 1));
            api.call("POST", "/v1/ops/maker-checker/proposals/" + proposal + "/approve",
                    api.token("dbg-checker-" + s, "ops", "ops_admin"), null, Map.of("note", "ok"));
        }
        assertThat(db.sql("SELECT status FROM merchant WHERE id = ?::uuid").param(merchant).query(String.class).single())
                .as("a merchant with no KYB file must not become active").isNotEqualTo("active");
    }

    /** a cashier (or a view-scoped API key) can read the directors' personal data in the KYB file. */
    @Test void cashierCannotReadDirectorsPersonalData() {
        String owner = api.token("dbg-own2-" + s);
        String merchant = newMerchant(owner, "Asante Foods");
        submitKyb(merchant, owner);
        String cashierSubject = "dbg-cashier-" + s;
        String cashier = api.token(cashierSubject);
        String branch = api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", "Osu"))
                .body().path("id").asString();
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + cashierSubject, owner, null,
                Map.of("role", "cashier", "branchId", branch)).status()).isEqualTo(200);
        var read = api.call("GET", "/v1/merchants/" + merchant + "/kyb", cashier, null, null);
        assertThat(read.body().toString()).as("cashier sees director date of birth").doesNotContain("1985-04-12");
        assertThat(read.status()).isEqualTo(403);
    }

    /** a staff member who belongs to the business can accept its KYB documents. */
    @Test void staffMemberOfTheBusinessCannotAcceptItsOwnKybDocuments() {
        String insiderSubject = "dbg-insider-" + s;
        String insiderAsOwner = api.token(insiderSubject, "onboarding_officer");
        String merchant = newMerchant(insiderAsOwner, "Insider Foods");
        String adminSubject = "dbg-admin-" + s;
        String admin = api.token(adminSubject);
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + adminSubject, insiderAsOwner, null,
                Map.of("role", "admin")).status()).isEqualTo(200);
        submitKyb(merchant, admin, insiderAsOwner);
        var file = api.call("GET", "/v1/ops/merchants/" + merchant + "/kyb", insiderAsOwner, null, null);
        String doc = file.body().path("documents").get(0).path("id").asString();
        var accepted = api.call("POST", "/v1/ops/merchants/" + merchant + "/kyb/documents/" + doc + "/review",
                insiderAsOwner, null, Map.of("decision", "accept"));
        assertThat(accepted.status()).as("the business's own owner reviewed its KYB document: " + accepted.body())
                .isEqualTo(403);
    }
}
