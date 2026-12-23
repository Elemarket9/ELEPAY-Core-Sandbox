package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Signing out ends the session on the server, so a copied token stops working at once. */
class SignOutIT extends PostgresTestBase {
    @LocalServerPort int port;

    @Test
    void aSignedOutTokenIsRefused() {
        var api = new TestApi(port);
        String token = api.token("signout-" + UUID.randomUUID(), "ops", "ops_admin");
        String probe = "/v1/ops/maker-checker/proposals";
        assertThat(api.call("GET", probe, token, null, null).status()).isEqualTo(200);

        var out = api.call("POST", "/v1/auth/logout", token, null, Map.of());
        assertThat(out.status()).as(String.valueOf(out.body())).isEqualTo(200);
        assertThat(out.body().get("signedOut").asBoolean()).isTrue();

        assertThat(api.call("GET", probe, token, null, null).status()).isEqualTo(401);
    }

    @Test
    void signingOutEverywhereEndsEveryTokenOfTheAccount() {
        var api = new TestApi(port);
        String subject = "signout-all-" + UUID.randomUUID();
        String first = api.token(subject, "ops", "ops_admin");
        String second = api.token(subject, "ops", "ops_admin");
        String probe = "/v1/ops/maker-checker/proposals";
        assertThat(api.call("GET", probe, second, null, null).status()).isEqualTo(200);

        var out = api.call("POST", "/v1/auth/logout", first, null, Map.of("everywhere", true));
        assertThat(out.status()).as(String.valueOf(out.body())).isEqualTo(200);

        assertThat(api.call("GET", probe, first, null, null).status()).isEqualTo(401);
        assertThat(api.call("GET", probe, second, null, null).status()).isEqualTo(401);
    }

    @Test
    void signingOutNeedsASession() {
        var api = new TestApi(port);
        assertThat(api.call("POST", "/v1/auth/logout", null, null, Map.of()).status()).isEqualTo(401);
    }
}
