package com.elepay.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A limited company builds its KYB file, submits it, staff review the documents and approve. */
class MerchantKybIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired MerchantKyb kyb;
    @Autowired JdbcClient db;

    private static final String PDF = Base64.getEncoder().encodeToString("%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF".getBytes(StandardCharsets.US_ASCII));

    @BeforeEach void gateOn() { kyb.setRequiredForApproval(true); }

    @AfterEach void gateOff() { kyb.setRequiredForApproval(false); }

    @Test void limitedCompanyGoesFromDraftToApproved() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("kyb-owner-" + s);
        String merchant = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Asante Foods Ltd " + s,
                "tradingName", "Asante Foods", "kind", "merchant", "contactPhone", "+233244000111",
                "contactEmail", "asante" + s + "@example.com")).body().path("id").asString();
        String base = "/v1/merchants/" + merchant + "/kyb";

        var empty = api.call("GET", base, owner, null, null);
        assertThat(empty.body().path("status").asString()).isEqualTo("DRAFT");
        assertThat(empty.body().path("missing").size()).isGreaterThan(5);
        assertThat(empty.body().path("options").path("industries").toString()).contains("FOOD_AND_RESTAURANTS");

        assertThat(api.call("PUT", base + "/profile", owner, null, Map.of("businessType", "LIMITED_COMPANY",
                "digitalAddress", "Accra central")).status()).as("bad GhanaPost GPS address").isEqualTo(400);
        Map<String, Object> profile = new HashMap<>(Map.of("businessType", "LIMITED_COMPANY", "registrationNumber", "CS123456789",
                "tin", "C0012345678", "industry", "FOOD_AND_RESTAURANTS", "description", "Packaged jollof and kenkey for offices",
                "digitalAddress", "GA-183-8164", "city", "Accra", "region", "greater accra",
                "expectedMonthlyVolumePesewas", 5_000_000, "averageTicketPesewas", 5_000));
        profile.put("sellsOnline", false);
        var saved = api.call("PUT", base + "/profile", owner, null, profile);
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(saved.body().path("profile").path("region").asString()).isEqualTo("Greater Accra");
        assertThat(saved.body().path("ownershipThresholdBps").asInt()).isEqualTo(500);

        var person = api.call("POST", base + "/people", owner, null, Map.of("fullName", "Yaw Asante", "director", true,
                "ownershipBps", 6000, "dateOfBirth", "1985-04-12", "nationality", "GH", "idNumber", "GHA-123456789-7", "pep", false));
        assertThat(person.status()).as(person.body().toString()).isEqualTo(200);
        assertThat(person.body().toString()).doesNotContain("GHA-123456789-7").contains("\"idDocumentLast3\":\"9-7\"");
        assertThat(api.call("POST", base + "/people", owner, null, Map.of("fullName", "Yaw Asante", "director", false,
                "ownershipBps", 1000, "dateOfBirth", "1985-04-12", "nationality", "GH", "idNumber", "GHA-123456789-7"))
                .status()).as("same person twice").isEqualTo(409);
        assertThat(api.call("POST", base + "/people", owner, null, Map.of("fullName", "Ama Owusu", "ownershipBps", 5000,
                "dateOfBirth", "1990-01-01", "nationality", "GH", "idNumber", "GHA-987654321-7")).status())
                .as("over 100% ownership").isEqualTo(400);
        String personId = person.body().path("people").get(0).path("id").asString();

        assertThat(api.call("POST", base + "/documents", owner, null, Map.of("documentType", "CERTIFICATE_OF_INCORPORATION",
                "fileName", "cert.exe", "contentBase64", Base64.getEncoder().encodeToString("MZ not a pdf".getBytes())))
                .status()).as("only PDF, JPEG or PNG").isEqualTo(400);
        for (var doc : new String[][]{{"CERTIFICATE_OF_INCORPORATION", null}, {"COMPANY_EXTRACT", null}, {"PERSON_ID", personId}}) {
            Map<String, Object> body = new HashMap<>(Map.of("documentType", doc[0], "fileName", doc[0].toLowerCase() + ".pdf", "contentBase64", PDF));
            if (doc[1] != null) body.put("personId", doc[1]);
            var up = api.call("POST", base + "/documents", owner, null, body);
            assertThat(up.status()).as(up.body().toString()).isEqualTo(200);
        }
        var temporary = api.call("POST", base + "/documents", owner, null, Map.of("documentType", "COMPANY_EXTRACT",
                "fileName", "temporary.pdf", "contentBase64", PDF));
        assertThat(temporary.status()).isEqualTo(200);
        String temporaryId = null;
        for (var doc : temporary.body().path("documents")) {
            if ("temporary.pdf".equals(doc.path("fileName").asString())) temporaryId = doc.path("id").asString();
        }
        assertThat(temporaryId).isNotNull();
        assertThat(api.call("DELETE", base + "/documents/" + temporaryId, owner, null, null).status()).isEqualTo(200);
        assertThat(db.sql("SELECT encrypted_content FROM merchant_kyb_document WHERE merchant_id = ?::uuid LIMIT 1")
                .param(merchant).query(String.class).single()).doesNotContain("PDF");

        assertThat(api.call("POST", base + "/submission", owner, null, Map.of("termsVersion", "2026-12", "acceptTerms", true,
                "confirmAllOwnersListed", false, "confirmInformationTrue", true)).status()).isEqualTo(400);
        var submitted = api.call("POST", base + "/submission", owner, null, Map.of("termsVersion", MerchantKyb.TERMS_VERSION,
                "acceptTerms", true, "confirmAllOwnersListed", true, "confirmInformationTrue", true));
        assertThat(submitted.body().path("status").asString()).as(submitted.body().toString()).isEqualTo("SUBMITTED");
        assertThat(api.call("PUT", base + "/profile", owner, null, profile).status()).as("locked after submission").isEqualTo(409);

        String officer = api.token("kyb-officer-" + s, "onboarding_officer");
        var review = Map.of("decision", "approve");
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", officer, null, review).status())
                .as("documents not reviewed yet").isEqualTo(409);

        var file = api.call("GET", "/v1/ops/merchants/" + merchant + "/kyb", officer, null, null);
        String firstDoc = file.body().path("documents").get(0).path("id").asString();
        var opened = api.call("GET", "/v1/ops/merchants/" + merchant + "/kyb/documents/" + firstDoc + "/content", officer, null, null);
        assertThat(opened.body().path("contentBase64").asString()).isEqualTo(PDF);
        assertThat(api.call("GET", "/v1/ops/merchants/" + merchant + "/kyb/documents/" + firstDoc + "/content",
                api.token("kyb-support-" + s, "support_agent"), null, null).status()).isEqualTo(403);
        for (var d : file.body().path("documents")) {
            var r = api.call("POST", "/v1/ops/merchants/" + merchant + "/kyb/documents/" + d.path("id").asString() + "/review",
                    officer, null, Map.of("decision", "accept"));
            assertThat(r.status()).isEqualTo(200);
        }
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/kyb/changes-requested", officer, null,
                Map.of("note", "Confirm the business information again")).status()).isEqualTo(200);
        assertThat(api.call("DELETE", base + "/people/" + personId, owner, null, null).status())
                .as("person deletion cannot cascade to an accepted identity document").isEqualTo(409);
        assertThat(api.call("DELETE", base + "/documents/" + firstDoc, owner, null, null).status()).isEqualTo(404);
        assertThat(api.call("POST", base + "/submission", owner, null, Map.of("termsVersion", MerchantKyb.TERMS_VERSION,
                "acceptTerms", true, "confirmAllOwnersListed", true, "confirmInformationTrue", true)).status()).isEqualTo(200);
        var approved = api.call("POST", "/v1/ops/merchants/" + merchant + "/review", officer, null, review);
        assertThat(approved.status()).as(approved.body().toString()).isEqualTo(200);
        assertThat(approved.body().path("status").asString()).isEqualTo("active");
        assertThat(api.call("GET", base, owner, null, null).body().path("status").asString()).isEqualTo("APPROVED");
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/kyb/documents/" + firstDoc + "/review",
                officer, null, Map.of("decision", "reject", "note", "Late edit")).status())
                .as("an approved file cannot be mutated by document review").isEqualTo(409);
    }

    @Test void staffCanSendTheFileBackAndASoleProprietorNeedsOneOwner() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("kyb-sp-" + s);
        String merchant = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Efua Mensah Enterprise " + s,
                "tradingName", "Efua Beauty", "kind", "merchant", "contactPhone", "+233244000222",
                "contactEmail", "efua" + s + "@example.com")).body().path("id").asString();
        String base = "/v1/merchants/" + merchant + "/kyb";
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("kyb-off2-" + s, "onboarding_officer"),
                null, Map.of("decision", "approve")).status()).as("no KYB file yet").isEqualTo(409);

        Map<String, Object> profile = new HashMap<>(Map.of("businessType", "SOLE_PROPRIETORSHIP", "registrationNumber", "BN987654321",
                "tin", "GHA-111222333-2", "industry", "FASHION", "description", "Hair and beauty products",
                "digitalAddress", "AK-485-9323", "city", "Kumasi", "region", "Ashanti",
                "expectedMonthlyVolumePesewas", 800_000, "averageTicketPesewas", 3_000));
        profile.put("sellsOnline", true);
        var saved = api.call("PUT", base + "/profile", owner, null, profile);
        assertThat(saved.body().path("missing").toString()).contains("profile.website").contains("people.proprietor");
        assertThat(saved.body().path("profile").path("tin").asString()).isEqualTo("GHA-********3-2");
        assertThat(saved.body().toString()).doesNotContain("GHA-111222333-2");
        assertThat(db.sql("SELECT tin FROM merchant_kyb_profile WHERE merchant_id = ?::uuid")
                .param(merchant).query(String.class).single()).isEqualTo("GHA-********3-2");
        String hash = db.sql("SELECT personal_tin_hash FROM merchant_kyb_profile WHERE merchant_id = ?::uuid")
                .param(merchant).query(String.class).single();
        assertThat(hash).startsWith("h2:").doesNotContain("GHA-111222333-2");
        profile.put("tin", "GHA-********3-2");
        assertThat(api.call("PUT", base + "/profile", owner, null, profile).status()).isEqualTo(200);
        assertThat(db.sql("SELECT personal_tin_hash FROM merchant_kyb_profile WHERE merchant_id = ?::uuid")
                .param(merchant).query(String.class).single()).isEqualTo(hash);
        profile.put("tin", "GHA-********4-5");
        assertThat(api.call("PUT", base + "/profile", owner, null, profile).status()).isEqualTo(400);

        String cashierSub = "kyb-cashier-" + s;
        assertThat(api.call("PUT", base + "/profile", api.token(cashierSub), null, profile).status()).isIn(403, 404);
    }

    @Test void significantControlDoesNotRequireShares() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("kyb-control-" + s);
        String merchant = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Control Ltd " + s,
                "tradingName", "Control Ltd", "kind", "merchant", "contactPhone", "+233244000333")).body().path("id").asString();
        String base = "/v1/merchants/" + merchant + "/kyb/people";
        var person = api.call("POST", base, owner, null, Map.of("fullName", "Kofi Acquah", "director", false,
                "ownershipBps", 0, "dateOfBirth", "1985-04-12", "nationality", "GH", "idNumber", "GHA-123456789-7",
                "significantControl", true));
        assertThat(person.status()).as(person.body().toString()).isEqualTo(200);
        assertThat(person.body().path("people").get(0).path("significantControl").asBoolean()).isTrue();
        assertThat(person.body().path("missing").toString()).contains("documents.person_id.");
        assertThat(MerchantKyb.threshold("SOLE_PROPRIETORSHIP")).isEqualTo(10_000);
        assertThat(MerchantKyb.threshold("PARTNERSHIP")).isZero();
        assertThat(MerchantKyb.threshold("LIMITED_COMPANY")).isEqualTo(500);
    }

    @Test void llcRequiresFivePercentUboOrSignificantControlAndRejectsBadExtension() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("kyb-ubo-" + s);
        String merchant = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Threshold Ltd " + s,
                "tradingName", "Threshold Ltd", "kind", "merchant", "contactPhone", "+233244000444")).body().path("id").asString();
        String base = "/v1/merchants/" + merchant + "/kyb";

        // Omitting sellsOnline defaults cleanly to false instead of failing JSON binding.
        Map<String, Object> profile = new HashMap<>(Map.of("businessType", "LIMITED_COMPANY", "registrationNumber", "CS223456789",
                "tin", "C0022345678", "industry", "GENERAL_RETAIL", "description", "Retail shop",
                "digitalAddress", "GA-183-8164", "city", "Accra", "region", "Greater Accra",
                "expectedMonthlyVolumePesewas", 1_000_000, "averageTicketPesewas", 2_000));
        var saved = api.call("PUT", base + "/profile", owner, null, profile);
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(saved.body().path("profile").path("sellsOnline").asBoolean()).isFalse();

        // Invalid Luhn check digit rejected.
        assertThat(api.call("POST", base + "/people", owner, null, Map.of("fullName", "Bad Luhn", "director", true,
                "ownershipBps", 400, "dateOfBirth", "1985-04-12", "nationality", "GH", "idNumber", "GHA-123456789-0")).status())
                .isEqualTo(400);

        // Director with only 4% (400 bps) and no significantControl must still flag people.owners.
        var belowThreshold = api.call("POST", base + "/people", owner, null, Map.of("fullName", "Four Percent", "director", true,
                "ownershipBps", 400, "dateOfBirth", "1985-04-12", "nationality", "GH", "idNumber", "GHA-123456789-7",
                "significantControl", false));
        assertThat(belowThreshold.status()).isEqualTo(200);
        assertThat(belowThreshold.body().path("missing").toString()).contains("people.owners");

        // Valid PDF bytes disguised with .exe extension must be rejected.
        assertThat(api.call("POST", base + "/documents", owner, null, Map.of("documentType", "CERTIFICATE_OF_INCORPORATION",
                "fileName", "evil.exe", "contentBase64", PDF)).status())
                .as("disallowed extension even with valid PDF bytes").isEqualTo(400);

        // Adding a 5% (500 bps) beneficial owner clears people.owners.
        var atThreshold = api.call("POST", base + "/people", owner, null, Map.of("fullName", "Five Percent", "director", false,
                "ownershipBps", 500, "dateOfBirth", "1990-01-01", "nationality", "GH", "idNumber", "GHA-987654321-7",
                "significantControl", false));
        assertThat(atThreshold.status()).isEqualTo(200);
        assertThat(atThreshold.body().path("missing").toString()).doesNotContain("people.owners");
    }
}
