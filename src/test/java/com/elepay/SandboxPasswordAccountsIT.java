package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

@ActiveProfiles(value = "sandbox", inheritProfiles = false)
@TestPropertySource(properties = {
        "elepay.environment=sandbox",
        "elepay.rails.sandbox.enabled=true",
        "elepay.sandbox.password-accounts-enabled=true",
        "elepay.security.dev-jwt-secret=false",
        "elepay.auth.jwt-signing-secret=sandbox-integration-fixture-not-used-externally"
})
class SandboxPasswordAccountsIT extends PostgresTestBase {
    @LocalServerPort int port;

    @Test
    void testerCanRegisterAndSignInWithoutContactDetailsAndHasNoOpsPrivileges() {
        var client = RestClient.create("http://127.0.0.1:" + port);
        var user = "tester-" + UUID.randomUUID().toString().substring(0, 8);
        var password = "Sandbox password fixture 88";
        var endpoint = "/v1/auth/sandbox/access";
        var registration = client.post().uri(endpoint).body(Map.of(
                "action", "register", "username", user, "password", password)).retrieve().body(JsonNode.class);
        assertThat(registration).isNotNull();
        var bearer = registration.get("accessToken").asString();
        assertThat(bearer).isNotBlank();
        assertThat(registration.has("challengeId")).isFalse();
        var profile = client.get().uri("/v1/auth/me").headers(h -> h.setBearerAuth(bearer))
                .retrieve().body(JsonNode.class);
        assertThat(profile.get("primaryRole").asString()).isEqualTo("customer");
        assertThat(profile.get("isOps").asBoolean()).isFalse();
        assertThat(registration.get("merchantCode").asString()).matches("[0-9]{6}");
        var wallet = client.get().uri("/v1/wallet").headers(h -> h.setBearerAuth(bearer))
                .retrieve().body(JsonNode.class);
        assertThat(wallet).isNotNull();
        var shops = client.get().uri("/v1/merchants").headers(h -> h.setBearerAuth(bearer))
                .retrieve().body(JsonNode.class);
        assertThat(shops.size()).isEqualTo(1);
        assertThat(shops.get(0).get("merchantCode").asString()).isEqualTo(registration.get("merchantCode").asString());
        assertThat(client.get().uri("/v1/auth/admin/accounts").headers(h -> h.setBearerAuth(bearer))
                .<Integer>exchange((req, res) -> res.getStatusCode().value())).isEqualTo(403);
        assertThat(client.post().uri(endpoint).body(Map.of(
                "action", "login", "username", user, "password", "Wrong sandbox password"))
                .<Integer>exchange((req, res) -> res.getStatusCode().value())).isEqualTo(401);
        var login = client.post().uri(endpoint).body(Map.of(
                "action", "login", "username", user, "password", password)).retrieve().body(JsonNode.class);
        assertThat(login.get("accessToken").asString()).isNotBlank().isNotEqualTo(bearer);
        assertThat(client.post().uri("/v1/auth/login").body(Map.of(
                "identifier", user + "@tester.elepay.invalid", "password", password))
                .<Integer>exchange((req, res) -> res.getStatusCode().value())).isEqualTo(401);
    }
}
