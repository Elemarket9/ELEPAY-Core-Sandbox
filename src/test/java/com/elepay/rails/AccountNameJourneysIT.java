package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.VerificationDelivery;
import com.elepay.ledger.Ledger;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {
    "elepay.notifications.sms.provider=log",
    "elepay.notifications.email.provider=log",
    "elepay.security.destination-oob-required=true",
    "elepay.security.destination-name-match-required=true",
    "elepay.security.destination-cooling-off-hours=24"
})
class AccountNameJourneysIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired VerificationDelivery verification;
    @Autowired JdbcClient db;
    @Autowired Ledger ledger;

    TestApi api;
    String owner, base;
    UUID merchant;

    @BeforeEach void createMerchant() {
        api = new TestApi(port);
        String id = UUID.randomUUID().toString();
        owner = api.token("lookup-owner-" + id);
        String ops = api.token("lookup-ops-" + id, "ops");
        var created = api.call("POST", "/v1/merchants", owner, null, Map.of(
                "legalName", "SIMULATED ACCOUNT HOLDER 0005", "tradingName", "Test Lookup " + id.substring(0, 7),
                "kind", "merchant", "contactPhone", TestApi.uniquePhone()));
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        merchant = UUID.fromString(created.body().path("id").asString());
        var review = api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 24));
        assertThat(review.status()).as(review.body().toString()).isEqualTo(200);
        assertThat(review.body().path("status").asString()).isEqualTo("active");
        base = "/v1/merchants/" + merchant + "/settlement-destinations";
    }

    @Test void momoAndBankPreviewsDoNotCreateDestinationsOrMoveFunds() {
        long available = ledger.balance(Ledger.code("merchant", merchant, "available", Ledger.GHS));
        var momo = preview("momo", "mtn", "0245550005");
        var bank = preview("bank", "example-bank", "0010005");
        assertMasked(momo);
        assertMasked(bank);
        assertThat(destinationCount()).isZero();
        assertThat(ledger.balance(Ledger.code("merchant", merchant, "available", Ledger.GHS))).isEqualTo(available);

        var saved = api.call("POST", base, owner, null, Map.of("type", "bank", "network", "example-bank",
                "accountNumber", "0010005", "accountName", "SIMULATED ACCOUNT HOLDER 0005"));
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(saved.body().path("accountNumber").asString()).isEqualTo("0010005");
        assertThat(saved.body().path("verification").asString()).isEqualTo("verified");
        assertThat(saved.body().path("oobVerificationStatus").asString()).isEqualTo("pending_oob");
        assertThat(OffsetDateTime.parse(saved.body().path("coolingOffUntil").asString())).isAfter(OffsetDateTime.now());
        assertThat(destinationCount()).isOne();
    }

    @Test void momoNetworkCodeIsCaseInsensitiveForPreviewAndSave() {
        // Merchants type the network into a free-text box; "MTN" must reach the same lookup route as "mtn".
        assertMasked(preview("momo", "MTN", "0245550005"));
        assertMasked(preview("momo", " Mtn ", "0245550005"));
        var saved = api.call("POST", base, owner, null, Map.of("type", "momo", "network", "MTN",
                "accountNumber", "0245550005", "accountName", "SIMULATED ACCOUNT HOLDER 0005"));
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(saved.body().path("network").asString()).isEqualTo("mtn");
        assertThat(saved.body().path("verification").asString()).isEqualTo("verified");
        assertThat(db.sql("select network from settlement_destination where owner_type='merchant' and owner_id=:id")
                .param("id", merchant).query(String.class).single()).isEqualTo("mtn");
    }

    /** Registers and verifies a native sign-in account; returns {email, accessToken}. */
    private String[] nativeUser(String fullName) {
        String email = "owner-" + UUID.randomUUID() + "@example.test";
        String phone = "+" + TestApi.uniquePhone();
        var reg = api.call("POST", "/v1/auth/register", null, null, Map.of(
                "fullName", fullName, "email", email, "phone", phone, "password", "SyntheticPass123!"));
        assertThat(reg.status()).as(reg.body().toString()).isLessThan(300);
        var verified = api.call("POST", "/v1/auth/verify", null, null, Map.of(
                "challengeId", reg.body().path("challengeId").asString(),
                "emailCode", verification.lastDispatchedForTest("email", email).code(),
                "smsCode", verification.lastDispatchedForTest("sms", phone).code()));
        assertThat(verified.status()).as(verified.body().toString()).isEqualTo(200);
        return new String[]{email, verified.body().path("accessToken").asString()};
    }

    @Test void foundingOwnersOwnNameIsApprovedWhenTheBusinessNameDiffers() {
        // The business is "Example Ventures Ltd"; its owner's wallet is in the owner's own name.
        String[] founder = nativeUser("Simulated Account Holder 0007");
        String ops = api.token("lookup-ops-" + UUID.randomUUID(), "ops");
        var created = api.call("POST", "/v1/merchants", founder[1], null, Map.of(
                "legalName", "Example Ventures Ltd", "tradingName", "Example " + UUID.randomUUID().toString().substring(0, 7),
                "kind", "merchant", "contactPhone", TestApi.uniquePhone()));
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        String id = created.body().path("id").asString();
        assertThat(api.call("POST", "/v1/ops/merchants/" + id + "/review", ops, null,
                Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 24)).status()).isEqualTo(200);
        String destinations = "/v1/merchants/" + id + "/settlement-destinations";
        java.util.function.Function<String, TestApi.Response> preview = number -> api.call("POST",
                destinations + "/account-name-preview", founder[1], null,
                Map.of("type", "momo", "network", "mtn", "accountNumber", number));

        assertMasked(preview.apply("0245550007"));                       // founding owner's name
        assertThat(preview.apply("0245550006").body().path("status").asString()).isEqualTo("unconfirmed"); // someone else
        var saved = api.call("POST", destinations, founder[1], null, Map.of("type", "momo", "network", "mtn",
                "accountNumber", "0245550007", "accountName", "Simulated Account Holder 0007"));
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(saved.body().path("verification").asString()).isEqualTo("verified");

        // Owners can add owners, so a later owner's name never approves a destination.
        String[] added = nativeUser("Simulated Account Holder 0008");
        assertThat(api.call("PUT", "/v1/merchants/" + id + "/members/" + added[0], founder[1], null,
                Map.of("role", "owner")).status()).isEqualTo(200);
        assertThat(preview.apply("0245550008").body().path("status").asString()).isEqualTo("unconfirmed");
        var unverified = api.call("POST", destinations, founder[1], null, Map.of("type", "momo", "network", "mtn",
                "accountNumber", "0245550008", "accountName", "Simulated Account Holder 0008"));
        assertThat(unverified.body().path("verification").asString()).isNotEqualTo("verified");

        // Once the founder is no longer an owner, their name stops approving destinations too.
        assertThat(api.call("DELETE", "/v1/merchants/" + id + "/members/" + founder[0], added[1], null, null)
                .status()).isEqualTo(200);
        var afterRemoval = api.call("POST", destinations + "/account-name-preview", added[1], null,
                Map.of("type", "momo", "network", "mtn", "accountNumber", "0245550007"));
        assertThat(afterRemoval.body().path("status").asString()).isEqualTo("unconfirmed");
    }

    @Autowired com.elepay.common.PlatformSettings platformSettings;
    @Autowired NameVerifications nameVerifications;

    private void setting(com.elepay.common.SettingDefinition d, String value) {
        platformSettings.apply(d.key(), value, platformSettings.version(d.key()), "test-checker", "test-maker", null, "test");
    }

    @Test void operationsSwitchLookupsOffAndPauseNetworksFromTheConsoleWithoutARedeploy() {
        try {
            setting(NameLookupSettings.MOMO_ENABLED, "false");
            assertThat(preview("momo", "mtn", "0245550005").body().path("status").asString()).isEqualTo("disabled");
            assertThat(nameVerifications.verify("momo", "mtn", "233245550005").outcome())
                    .as("payouts and wallet transfers use the same switch").isEqualTo(NameVerification.Outcome.UNAVAILABLE);
            assertMasked(preview("bank", "example-bank", "0010005"));
            setting(NameLookupSettings.MOMO_ENABLED, "true");
            assertMasked(preview("momo", "mtn", "0245550005"));

            setting(NameLookupSettings.PAUSED_NETWORKS, " MTN , example-bank ");
            assertThat(platformSettings.get(NameLookupSettings.PAUSED_NETWORKS)).isEqualTo("example-bank,mtn");
            assertThat(preview("momo", "mtn", "0245550005").body().path("status").asString()).isEqualTo("disabled");
            assertThat(preview("bank", "example-bank", "0010005").body().path("status").asString()).isEqualTo("disabled");
        } finally {
            setting(NameLookupSettings.MOMO_ENABLED, "true");
            setting(NameLookupSettings.PAUSED_NETWORKS, "none");
        }
        assertMasked(preview("momo", "mtn", "0245550005"));
    }

    @Test void providerUnavailabilityAndDifferentNameHaveSeparateReadOnlyOutcomes() {
        var unavailable = preview("bank", "example-bank", "0010009");
        assertThat(unavailable.status()).isEqualTo(200);
        assertThat(unavailable.body().path("status").asString()).isEqualTo("unavailable");
        assertThat(unavailable.body().path("registeredName").isNull()).isTrue();
        var unmatched = preview("momo", "mtn", "0245550006");
        assertThat(unmatched.status()).isEqualTo(200);
        assertThat(unmatched.body().path("status").asString()).isEqualTo("unconfirmed");
        assertThat(unmatched.body().path("registeredName").isNull()).isTrue();
        assertThat(destinationCount()).isZero();

        var saved = api.call("POST", base, owner, null, Map.of("type", "momo", "network", "mtn",
                "accountNumber", "0245550006", "accountName", "Unconfirmed Name"));
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(saved.body().path("verification").asString()).isEqualTo("unverified");
        assertThat(saved.body().path("verifiedName").isNull()).isTrue();
        var listed = api.call("GET", base, owner, null, null);
        assertThat(listed.body().get(0).path("verifiedName").isNull()).isTrue();
    }

    @Test void destinationPreviewRequiresMerchantManagementAccess() {
        var body = Map.of("type", "momo", "network", "mtn", "accountNumber", "0245550005");
        assertThat(api.call("POST", base + "/account-name-preview", null, null, body).status()).isEqualTo(401);
        String outsider = api.token("lookup-outsider-" + UUID.randomUUID());
        assertThat(api.call("POST", base + "/account-name-preview", outsider, null, body).status()).isEqualTo(404);
        assertThat(destinationCount()).isZero();
    }

    @Test void signedInCheckoutUsesNativeVerifiedPhoneWithoutStartingPayment() {
        String raw = TestApi.uniquePhone();
        String phone = "+" + raw.substring(0, raw.length() - 1) + "5";
        String email = "lookup-" + UUID.randomUUID() + "@example.test";
        var reg = api.call("POST", "/v1/auth/register", null, null, Map.of(
                "fullName", "Example Payer", "email", email, "phone", phone, "password", "SyntheticPass123!"));
        assertThat(reg.status()).as(reg.body().toString()).isLessThan(300);
        var verified = api.call("POST", "/v1/auth/verify", null, null, Map.of(
                "challengeId", reg.body().path("challengeId").asString(),
                "emailCode", verification.lastDispatchedForTest("email", email).code(),
                "smsCode", verification.lastDispatchedForTest("sms", phone).code()));
        assertThat(verified.status()).as(verified.body().toString()).isEqualTo(200);
        String token = verified.body().path("accessToken").asString();
        assertThat(token).isNotBlank();

        var checkout = api.call("POST", "/v1/merchants/" + merchant + "/checkouts", owner, UUID.randomUUID().toString(),
                Map.of("amount", 1200, "orderReference", "NAME-LOOKUP"));
        assertThat(checkout.status()).as(checkout.body().toString()).isEqualTo(200);
        UUID checkoutId = db.sql("select id from checkout where reference=:ref")
                .param("ref", checkout.body().path("reference").asString()).query(UUID.class).single();
        String reference = checkout.body().path("reference").asString();
        String previewPath = "/v1/checkouts/" + reference + "/momo-name-preview";
        assertThat(api.call("POST", previewPath, null, null,
                Map.of("phone", phone, "network", "mtn")).status()).isEqualTo(401);
        var otherNumber = api.call("POST", previewPath, token, null,
                Map.of("phone", "0245550005", "network", "mtn"));
        assertThat(otherNumber.body().path("status").asString()).isEqualTo("unconfirmed");
        assertThat(otherNumber.body().path("registeredName").isNull()).isTrue();
        var reviewed = api.call("POST", previewPath, token, null,
                Map.of("phone", "0" + phone.substring(4), "network", "mtn"));
        assertMasked(reviewed);
        // API clients may send the network in any case; it is the same MoMo network.
        assertMasked(api.call("POST", previewPath, token, null, Map.of("phone", phone, "network", "MTN")));
        assertThat(db.sql("select count(*) from payment_attempt where checkout_id=:id").param("id", checkoutId)
                .query(Long.class).single()).isZero();
        assertThat(api.call("GET", "/v1/public/checkouts/" + reference, null, null, null)
                .body().path("status").asString()).isEqualTo("open");
        var normalPay = api.call("POST", "/v1/public/checkouts/" + reference + "/pay",
                null, UUID.randomUUID().toString(), Map.of("method", "momo", "network", "mtn", "phone", phone));
        assertThat(normalPay.status()).as(normalPay.body().toString()).isEqualTo(200);
        assertThat(normalPay.body().path("status").asString()).isEqualTo("processing");
        assertThat(db.sql("select count(*) from payment_attempt where checkout_id=:id").param("id", checkoutId)
                .query(Long.class).single()).isOne();

    }

    private TestApi.Response preview(String rail, String network, String number) {
        return api.call("POST", base + "/account-name-preview", owner, null,
                Map.of("type", rail, "network", network, "accountNumber", number));
    }

    private long destinationCount() {
        return db.sql("select count(*) from settlement_destination where owner_type='merchant' and owner_id=:id")
                .param("id", merchant).query(Long.class).single();
    }

    private static void assertMasked(TestApi.Response response) {
        assertThat(response.status()).as(response.body().toString()).isEqualTo(200);
        assertThat(response.body().path("status").asString()).isEqualTo("verified");
        assertThat(response.body().path("registeredName").asString()).matches("S\\*{3} A\\*{3} H\\*{3} [0-9]\\*{3}");
    }
}
