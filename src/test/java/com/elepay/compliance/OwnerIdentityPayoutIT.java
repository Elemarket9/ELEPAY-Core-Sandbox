package com.elepay.compliance;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.PlatformSettings;
import com.elepay.common.VerificationDelivery;
import com.elepay.merchant.MerchantPayoutSettings;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/** A merchant's founding owner proves their identity with a Ghana Card; the registry name approves payouts. */
@TestPropertySource(properties = {
    "elepay.test.nia-registry=true",
    "elepay.notifications.sms.provider=log",
    "elepay.notifications.email.provider=log",
    "elepay.security.destination-name-match-required=true"
})
class OwnerIdentityPayoutIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired VerificationDelivery verification;
    @Autowired PlatformSettings settings;
    @Autowired AccountIdentityVerifications identities;
    @Autowired JdbcClient db;
    TestApi api;

    @BeforeEach void setUp() { api = new TestApi(port); TestNiaRegistry.simulated = false; requireIdCheck(false); }
    @AfterEach void tearDown() { TestNiaRegistry.simulated = false; requireIdCheck(false); }

    private void requireIdCheck(boolean on) {
        String key = MerchantPayoutSettings.OWNER_NAME_REQUIRES_ID_CHECK.key();
        if (!settings.list().stream().filter(v -> v.key().equals(key)).findFirst().orElseThrow().value().equals(Boolean.toString(on))) {
            settings.apply(key, Boolean.toString(on), settings.version(key), "test-checker", "test-maker", null, "test");
        }
    }

    /** Registers and verifies a native account; returns {email, accessToken}. */
    private String[] user(String fullName) {
        String email = "idowner-" + UUID.randomUUID() + "@example.test";
        String phone = "+" + TestApi.uniquePhone();
        var reg = api.call("POST", "/v1/auth/register", null, null, Map.of(
                "fullName", fullName, "email", email, "phone", phone, "password", "SyntheticPass123!"));
        assertThat(reg.status()).as(reg.body().toString()).isLessThan(300);
        var ok = api.call("POST", "/v1/auth/verify", null, null, Map.of(
                "challengeId", reg.body().path("challengeId").asString(),
                "emailCode", verification.lastDispatchedForTest("email", email).code(),
                "smsCode", verification.lastDispatchedForTest("sms", phone).code()));
        assertThat(ok.status()).as(ok.body().toString()).isEqualTo(200);
        return new String[]{email, ok.body().path("accessToken").asString()};
    }

    private TestApi.Response checkCard(String token, String card, String typedName) {
        return api.call("POST", "/v1/identity/ghana-card", token, null,
                Map.of("idNumber", card, "fullName", typedName, "dateOfBirth", "1990-01-01"));
    }

    private String merchantFor(String token) {
        String ops = api.token("idops-" + UUID.randomUUID(), "ops");
        var created = api.call("POST", "/v1/merchants", token, null, Map.of(
                "legalName", "Example Trading Ventures", "tradingName", "Example " + UUID.randomUUID().toString().substring(0, 7),
                "kind", "merchant", "contactPhone", TestApi.uniquePhone()));
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        String id = created.body().path("id").asString();
        assertThat(api.call("POST", "/v1/ops/merchants/" + id + "/review", ops, null,
                Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 24)).status()).isEqualTo(200);
        return id;
    }

    private String preview(String token, String merchant, String number) {
        return api.call("POST", "/v1/merchants/" + merchant + "/settlement-destinations/account-name-preview", token, null,
                Map.of("type", "momo", "network", "mtn", "accountNumber", number)).body().path("status").asString();
    }

    @Test void verifiedRegistryNameApprovesTheOwnersWalletEvenWhenIdCheckIsRequired() {
        // Signed up as "Simulated Account Holder"; the registry's full name adds a further word, and the owner's
        // wallet (test provider: "SIMULATED ACCOUNT HOLDER <last 4>") carries the registry's full name.
        String[] owner = user("Simulated Account Holder");
        String card = TestNiaRegistry.card("1" + UUID.randomUUID().toString().replaceAll("\\D", "").substring(0, 7) + "7");
        TestNiaRegistry.NAMES.put(card, "SIMULATED ACCOUNT HOLDER 0007");
        String merchant = merchantFor(owner[1]);

        requireIdCheck(true);
        assertThat(preview(owner[1], merchant, "0245550007")).as("no ID check yet").isEqualTo("unconfirmed");

        var checked = checkCard(owner[1], card, "Simulated Account Holder");
        assertThat(checked.status()).as(checked.body().toString()).isEqualTo(200);
        assertThat(checked.body().path("status").asString()).isEqualTo("verified");
        assertThat(checked.body().path("maskedName").asString()).isEqualTo("S*** A*** H*** 0***");
        assertThat(checked.body().toString()).doesNotContain(card).doesNotContain("SIMULATED ACCOUNT HOLDER 0007");
        assertThat(api.call("GET", "/v1/identity", owner[1], null, null).body().path("status").asString()).isEqualTo("verified");

        assertThat(preview(owner[1], merchant, "0245550007")).isEqualTo("verified");
        var saved = api.call("POST", "/v1/merchants/" + merchant + "/settlement-destinations", owner[1], null,
                Map.of("type", "momo", "network", "mtn", "accountNumber", "0245550007", "accountName", "Simulated Account Holder 0007"));
        assertThat(saved.body().path("verification").asString()).isEqualTo("verified");
        assertThat(preview(owner[1], merchant, "0245550006")).as("someone else's wallet").isEqualTo("unconfirmed");
        // The stored evidence never holds the card number.
        assertThat(db.sql("select count(*) from account_identity_verification where document_hash like '%' || :n || '%'")
                .param("n", card.substring(4, 13)).query(Long.class).single()).isZero();
    }

    @Test void someoneElsesCardCannotBecomeTheAccountsIdentity() {
        String[] owner = user("Ama Serwaa Owusu");
        String strangersCard = TestNiaRegistry.card("2" + UUID.randomUUID().toString().replaceAll("\\D", "").substring(0, 8));
        TestNiaRegistry.NAMES.put(strangersCard, "KWAME OTHER PERSON");
        var mismatch = checkCard(owner[1], strangersCard, "Kwame Other Person");
        assertThat(mismatch.status()).isEqualTo(200);
        assertThat(mismatch.body().path("status").asString()).isEqualTo("name_mismatch");
        assertThat(identities.verifiedIdentityName(owner[0])).isEmpty();

        String ownCard = TestNiaRegistry.card("3" + UUID.randomUUID().toString().replaceAll("\\D", "").substring(0, 8));
        TestNiaRegistry.NAMES.put(ownCard, "AMA SERWAA OWUSU");
        assertThat(checkCard(owner[1], ownCard, "Ama Serwaa Owusu").body().path("status").asString()).isEqualTo("verified");
        assertThat(identities.verifiedIdentityName(owner[0])).contains("AMA SERWAA OWUSU");
        // Re-checking the same card is fine; a different card after that is a support matter.
        assertThat(checkCard(owner[1], ownCard, "Ama Serwaa Owusu").body().path("status").asString()).isEqualTo("verified");
        String another = TestNiaRegistry.card("4" + UUID.randomUUID().toString().replaceAll("\\D", "").substring(0, 8));
        TestNiaRegistry.NAMES.put(another, "AMA SERWAA OWUSU MENSAH");
        assertThat(checkCard(owner[1], another, "Ama Serwaa Owusu").status()).isEqualTo(409);
        assertThat(identities.verifiedIdentityName(owner[0])).contains("AMA SERWAA OWUSU");
    }

    @Test void simulatedChecksNeverCount() {
        TestNiaRegistry.simulated = true;
        String[] owner = user("Yaw Boateng");
        String card = TestNiaRegistry.card("5" + UUID.randomUUID().toString().replaceAll("\\D", "").substring(0, 8));
        TestNiaRegistry.NAMES.put(card, "YAW BOATENG");
        assertThat(checkCard(owner[1], card, "Yaw Boateng").body().path("status").asString()).isEqualTo("simulated");
        assertThat(identities.verifiedIdentityName(owner[0])).isEmpty();
    }

    @Test void identityEndpointsNeedASignedInPersonAndAValidCard() {
        assertThat(api.call("GET", "/v1/identity", null, null, null).status()).isEqualTo(401);
        String[] owner = user("Esi Nyarko");
        assertThat(checkCard(owner[1], "GHA-123456789-0", "Esi Nyarko").status())
                .isEqualTo(GhanaCardVerificationService.isValidFormat("GHA-123456789-0") ? 200 : 400);
        assertThat(api.call("GET", "/v1/identity", owner[1], null, null).body().path("status").asString())
                .isIn("not_started", "mismatched");
    }

    @Test void accountNameMustBeContainedInTheRegistryName() {
        assertThat(AccountIdentityVerifications.nameBelongsToAccount("Kofi Mensah", "KOFI ASARE MENSAH")).isTrue();
        assertThat(AccountIdentityVerifications.nameBelongsToAccount("kofi  mensah", "Mensah, Kofi")).isTrue();
        assertThat(AccountIdentityVerifications.nameBelongsToAccount("Kofi Mensah", "KOFI BOATENG")).isFalse();
        assertThat(AccountIdentityVerifications.nameBelongsToAccount("", "KOFI MENSAH")).isFalse();
    }
}
