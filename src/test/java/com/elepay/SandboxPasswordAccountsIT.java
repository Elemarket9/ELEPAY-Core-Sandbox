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
        "elepay.rails.default=sandbox",
        "elepay.rails.sandbox.enabled=true",
        "elepay.sandbox.password-accounts-enabled=true",
        "elepay.security.dev-jwt-secret=false",
        "elepay.auth.jwt-signing-secret=sandbox-integration-fixture-not-used-externally"
})
class SandboxPasswordAccountsIT extends PostgresTestBase {
    @LocalServerPort int port;

    @Test
    void publicContractIncludesOnlySandboxEndpointsAndStaffSchemaRemainsPrivate() {
        var http = RestClient.create("http://127.0.0.1:" + port);
        var curated = http.get().uri("/v3/api-docs").retrieve().body(JsonNode.class);
        assertThat(curated.get("info").get("title").asString()).isEqualTo("ELEPAY Core Sandbox API");
        assertThat(curated.get("paths").has("/v1/auth/sandbox/access")).isTrue();
        assertThat(curated.get("paths").has("/v1/merchants/{merchantId}/checkouts")).isTrue();
        assertThat(curated.get("paths").has("/v1/auth/admin/accounts")).isFalse();
        assertThat(curated.get("paths").has("/v1/rails/sandbox/callbacks")).isFalse();
        assertThat(curated.get("paths").size()).isLessThan(40);
        var sample = http.post().uri("/v1/auth/sandbox/access")
                .body(Map.of("action", "register", "username", "docs-" + UUID.randomUUID().toString().substring(0,8),
                        "password", "Docs-only test password fixture")).retrieve().body(JsonNode.class);
        String bearer = sample.get("accessToken").asString();
        for (String path : java.util.List.of("/v3/internal-api-docs", "/v3/internal-api-docs.yaml")) {
            assertThat(http.get().uri(path)
                    .<Integer>exchange((req,res) -> res.getStatusCode().value())).isEqualTo(401);
            assertThat(http.get().uri(path).headers(h -> h.setBearerAuth(bearer))
                    .<Integer>exchange((req,res) -> res.getStatusCode().value())).isEqualTo(403);
        }
    }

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

    @Test
    void fixedTestCreditCanOnlyBeAppliedOnceAndFundsARealSandboxCheckout() {
        var http = RestClient.create("http://127.0.0.1:" + port);
        String tag = UUID.randomUUID().toString().substring(0, 8);
        var buyer = http.post().uri("/v1/auth/sandbox/access").body(Map.of(
                "action","register","username","buyer-"+tag,"password","Test wallet checkout 234"))
                .retrieve().body(JsonNode.class);
        var seller = http.post().uri("/v1/auth/sandbox/access").body(Map.of(
                "action","register","username","seller-"+tag,"password","Test wallet checkout 987"))
                .retrieve().body(JsonNode.class);
        String bearer = buyer.get("accessToken").asString();
        String fund = "/v1/auth/sandbox/fund-wallet";
        assertThat(http.post().uri(fund).<Integer>exchange((req,res) -> res.getStatusCode().value())).isEqualTo(401);
        var first = http.post().uri(fund).headers(h -> h.setBearerAuth(bearer)).retrieve().body(JsonNode.class);
        var replay = http.post().uri(fund).headers(h -> h.setBearerAuth(bearer)).retrieve().body(JsonNode.class);
        assertThat(first.get("amount").asLong()).isEqualTo(10_000);
        assertThat(first.get("replay").asBoolean()).isFalse();
        assertThat(replay.get("replay").asBoolean()).isTrue();
        assertThat(first.get("reference")).isEqualTo(replay.get("reference"));
        var activity = http.get().uri("/v1/wallet/operations").headers(h -> h.setBearerAuth(bearer))
                .retrieve().body(JsonNode.class);
        assertThat(activity.size()).isEqualTo(1);
        String checkoutPath = "/v1/public/merchant-codes/" + seller.get("merchantCode").asString() + "/checkouts";
        String checkoutKey = UUID.randomUUID().toString();
        var checkout = http.post().uri(checkoutPath).header("Idempotency-Key", checkoutKey)
                .body(Map.of("amount",125)).retrieve().body(JsonNode.class);
        var checkoutReplay = http.post().uri(checkoutPath).header("Idempotency-Key", checkoutKey)
                .body(Map.of("amount",125)).retrieve().body(JsonNode.class);
        assertThat(checkoutReplay).isEqualTo(checkout);
        assertThat(http.post().uri(checkoutPath).header("Idempotency-Key", checkoutKey)
                .body(Map.of("amount",126)).<Integer>exchange((req,res) -> res.getStatusCode().value())).isEqualTo(409);
        String reference = checkout.get("reference").asString();
        http.post().uri("/v1/checkouts/"+reference+"/pay/wallet").headers(h -> h.setBearerAuth(bearer))
                .header("Idempotency-Key", UUID.randomUUID().toString()).retrieve().toBodilessEntity();
        var paid = http.get().uri("/v1/public/checkouts/"+reference+"/status").retrieve().body(JsonNode.class);
        assertThat(paid.get("status").asString()).isEqualToIgnoringCase("paid");
    }

    @Test
    void testersSendByUsernameThroughTheNormalWalletFlow() {
        var http = RestClient.create("http://127.0.0.1:" + port);
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String recipient = "recipient-" + tag;
        var sender = http.post().uri("/v1/auth/sandbox/access").body(Map.of("action", "register",
                "username", "sender-" + tag, "password", "Test wallet sender sample 14"))
                .retrieve().body(JsonNode.class).get("accessToken").asString();
        var receiver = http.post().uri("/v1/auth/sandbox/access").body(Map.of("action", "register",
                "username", recipient, "password", "Test wallet receiver sample 82"))
                .retrieve().body(JsonNode.class).get("accessToken").asString();
        String path = "/v1/auth/sandbox/wallet-recipient";
        assertThat(http.post().uri(path).body(Map.of("username", recipient))
                .<Integer>exchange((req, res) -> res.getStatusCode().value())).isEqualTo(401);
        http.post().uri("/v1/auth/sandbox/fund-wallet").headers(h -> h.setBearerAuth(sender))
                .retrieve().toBodilessEntity();
        var lookup = http.post().uri(path).headers(h -> h.setBearerAuth(sender))
                .body(Map.of("username", "@" + recipient.toUpperCase(java.util.Locale.ROOT)))
                .retrieve().body(JsonNode.class);
        assertThat(lookup.get("status").asString()).isEqualTo("verified");
        assertThat(lookup.get("destination").asString()).isEqualTo("@" + recipient);
        var missing = http.post().uri(path).headers(h -> h.setBearerAuth(sender))
                .body(Map.of("username", "missing-" + tag)).retrieve().body(JsonNode.class);
        assertThat(missing.get("status").asString()).isEqualTo("not_found");
        assertThat(http.post().uri("/v1/wallet/recipients/lookup").headers(h -> h.setBearerAuth(sender))
                .body(Map.of("phone", "233000100000", "rail", "wallet"))
                .<Integer>exchange((req, res) -> res.getStatusCode().value())).isEqualTo(400);
        var payload = Map.of("confirmationId", lookup.get("confirmationId").asString(), "amount", 100, "currency", "GHS");
        var preview = http.post().uri("/v1/wallet/transfers/preview")
                .headers(h -> h.setBearerAuth(sender)).body(payload).retrieve().body(JsonNode.class);
        assertThat(preview.get("total").asLong()).isEqualTo(100);
        String key = UUID.randomUUID().toString();
        var receipt = http.post().uri("/v1/wallet/transfers/confirmed").headers(h -> h.setBearerAuth(sender))
                .header("Idempotency-Key", key).body(payload).retrieve().body(JsonNode.class);
        assertThat(receipt.get("status").asString()).isEqualTo("completed");
        var replay = http.post().uri("/v1/wallet/transfers/confirmed").headers(h -> h.setBearerAuth(sender))
                .header("Idempotency-Key", key).body(payload).retrieve().body(JsonNode.class);
        assertThat(replay.get("reference")).isEqualTo(receipt.get("reference"));
        assertThat(available(http, sender)).isEqualTo(9900);
        assertThat(available(http, receiver)).isEqualTo(100);
    }

    private long available(RestClient http, String token) {
        var wallet = http.get().uri("/v1/wallet").headers(h -> h.setBearerAuth(token))
                .retrieve().body(JsonNode.class);
        for (var account : wallet.get("accounts")) {
            if (account.get("bucket").asString().equals("available")) return account.get("balance").asLong();
        }
        throw new AssertionError("Missing available wallet balance");
    }

    @Test
    void browserCardPageApprovesAndDeclinesOnlySyntheticAttempts() {
        var http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory(
                        java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NEVER).build()))
                .build();
        var seller = http.post().uri("/v1/auth/sandbox/access").body(Map.of("action","register",
                "username","card-"+UUID.randomUUID().toString().substring(0,8), "password","Card browser fixture 55"))
                .retrieve().body(JsonNode.class);
        String code = seller.get("merchantCode").asString();
        for (String scenario : java.util.List.of("approve","decline")) {
            var checkout = http.post().uri("/v1/public/merchant-codes/"+code+"/checkouts")
                    .body(Map.of("amount",247)).retrieve().body(JsonNode.class);
            var ref = checkout.get("reference").asString();
            String status = "/v1/public/checkouts/"+ref+"/status";
            var payment = http.post().uri("/v1/public/checkouts/"+ref+"/pay")
                    .header("Idempotency-Key",UUID.randomUUID().toString())
                    .body(Map.of("method","card")).retrieve().body(JsonNode.class);
            var authPath = java.net.URI.create(payment.get("redirectUrl").asString()).getPath();
            var html = http.get().uri(authPath).retrieve().body(String.class);
            assertThat(html).contains("Choose a prepaid test scenario", "ending 4242", "ending 0002");
            assertThat(http.get().uri(status).retrieve().body(JsonNode.class).get("status").asString()).isEqualTo("processing");
            assertThat(http.post().uri(authPath).contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                    .body("scenario=approve&proof=invalid").<Integer>exchange((request,response)->response.getStatusCode().value()))
                    .isEqualTo(403);
            var matcher = java.util.regex.Pattern.compile("name=\"proof\" value=\"([0-9a-f]+)\"").matcher(html);
            assertThat(matcher.find()).isTrue();
            String form = "scenario="+scenario+"&proof="+matcher.group(1);
            var location = http.post().uri(authPath).contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).exchange((request,response)-> {
                        assertThat(response.getStatusCode().value()).isEqualTo(303);
                        return response.getHeaders().getLocation();
                    });
            assertThat(location).isEqualTo(java.net.URI.create("/pay/"+ref));
            var terminal = http.get().uri(status).retrieve().body(JsonNode.class);
            assertThat(terminal.get("status").asString()).isEqualTo(scenario.equals("approve")?"paid":"open");
            if (scenario.equals("decline")) assertThat(terminal.get("railStatus").asString()).isEqualTo("failed");
            http.post().uri(authPath).contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).exchange((request,response)->response.getStatusCode().value());
            assertThat(http.get().uri(status).retrieve().body(JsonNode.class).get("status")).isEqualTo(terminal.get("status"));
        }
    }

    @Test
    void waiterOrderReachesKitchenAndClosesAfterRegisterPayment() {
        var http = RestClient.create("http://127.0.0.1:" + port);
        var id = UUID.randomUUID().toString().substring(0, 8);
        String password = "Unique browser waiter test 44";
        var endpoint = "/v1/auth/sandbox/access";
        var owner = http.post().uri(endpoint).body(Map.of("action","register","username","owner-"+id,"password",password))
                .retrieve().body(JsonNode.class).get("accessToken").asString();
        var waiter = http.post().uri(endpoint).body(Map.of("action","register","username","waiter-"+id,"password",password))
                .retrieve().body(JsonNode.class).get("accessToken").asString();
        var shop = http.get().uri("/v1/merchants").headers(h->h.setBearerAuth(owner)).retrieve().body(JsonNode.class).get(0).get("id").asString();
        String merchant = "/v1/merchants/"+shop;
        var branch = http.get().uri(merchant+"/branches").headers(h->h.setBearerAuth(owner))
                .retrieve().body(JsonNode.class).get(0).get("id").asString();
        http.post().uri("/v1/auth/sandbox/waiter").headers(h->h.setBearerAuth(owner))
                .body(Map.of("username","waiter-"+id,"merchantId",shop,"branchId",branch)).retrieve().toBodilessEntity();
        String room="/v1/restaurant/waiter/"+shop;
        var table=http.get().uri(room+"/tables").headers(h->h.setBearerAuth(waiter))
                .retrieve().body(JsonNode.class).get(0).get("id").asString();
        var item=http.get().uri(room+"/menu").headers(h->h.setBearerAuth(waiter))
                .retrieve().body(JsonNode.class).get(0).get("variantId").asString();
        var order=Map.of("tableId",table,"items",java.util.List.of(Map.of("variantId",item,"quantity",1,"course","MAIN")));
        String key=UUID.randomUUID().toString();
        var result=http.post().uri(room+"/orders").headers(h->h.setBearerAuth(waiter)).header("Idempotency-Key",key)
                .body(order).retrieve().body(JsonNode.class);
        var retry=http.post().uri(room+"/orders").headers(h->h.setBearerAuth(waiter)).header("Idempotency-Key",key)
                .body(order).retrieve().body(JsonNode.class);
        assertThat(result.get("ticketId").asString()).isNotBlank();
        assertThat(retry.get("ticketId").asString()).isEqualTo(result.get("ticketId").asString());
        assertThat(http.get().uri(room+"/orders").headers(h->h.setBearerAuth(waiter))
                .retrieve().body(JsonNode.class).size()).isEqualTo(1);
        String orderId = result.get("orderId").asString();
        String ticketId = result.get("ticketId").asString();
        String kitchen = "/v1/restaurant/kds/tickets/";
        var active = http.get().uri(kitchen+"active/"+shop).headers(h -> h.setBearerAuth(owner))
                .retrieve().body(JsonNode.class);
        assertThat(active.size()).isEqualTo(1);
        assertThat(active.get(0).get("id").asString()).isEqualTo(ticketId);
        assertThat(active.get(0).get("orderId").asString()).isEqualTo(orderId);
        for (String from : java.util.List.of("NEW","PREPARING")) {
            http.post().uri(kitchen+ticketId+"/advance").headers(h -> h.setBearerAuth(owner))
                    .body(Map.of("from",from,"actionId",UUID.randomUUID().toString()))
                    .retrieve().toBodilessEntity();
        }
        http.post().uri(room+"/orders/"+orderId+"/served").headers(h -> h.setBearerAuth(waiter))
                .header("Idempotency-Key", UUID.randomUUID().toString()).retrieve().toBodilessEntity();
        http.post().uri(room+"/orders/"+orderId+"/bill").headers(h -> h.setBearerAuth(waiter))
                .retrieve().toBodilessEntity();
        String closeTable = room+"/orders/"+orderId+"/close-table";
        assertThat(http.post().uri(closeTable).headers(h -> h.setBearerAuth(waiter))
                .<Integer>exchange((req,res) -> res.getStatusCode().value())).isEqualTo(409);

        var serial = "IT-" + id;
        String pos = "/v1/pos";
        var terminal = http.post().uri(pos+"/terminals/register").headers(h -> h.setBearerAuth(owner))
                .body(Map.of("merchantId",shop,"branchId",branch,"serialNumber",serial,"model","ELEPAY-T1",
                        "city","Accra","region","Greater Accra","country","GH","deviceName","Test register"))
                .retrieve().body(JsonNode.class);
        String terminalId = terminal.get("id").asString();
        http.post().uri(pos+"/terminals/pair").headers(h -> h.setBearerAuth(owner))
                .body(Map.of("serialNumber",serial,"pairingCode",terminal.get("pairingCode").asString()))
                .retrieve().toBodilessEntity();
        String cashier = http.post().uri(pos+"/cashiers/register").headers(h -> h.setBearerAuth(owner))
                .body(Map.of("merchantId",shop,"name","Sandbox Cashier","badgeNumber","IT-"+id,"pin","576334"))
                .retrieve().body(JsonNode.class).get("id").asString();
        String pay = pos+"/orders/"+orderId+"/register-cash";
        long due = http.get().uri(pos+"/orders/"+orderId).headers(h -> h.setBearerAuth(owner))
                .retrieve().body(JsonNode.class).get("totalPesewas").asLong();
        var cash = Map.of("terminalId",terminalId,"cashierId",cashier,"amountPesewas",due);
        var cashKey = UUID.randomUUID().toString();
        assertThat(http.post().uri(pay).headers(h -> h.setBearerAuth(owner)).header("Idempotency-Key", UUID.randomUUID().toString())
                .body(cash).<Integer>exchange((req,res) -> res.getStatusCode().value())).isEqualTo(409);
        http.post().uri(pos+"/shifts/open").headers(h -> h.setBearerAuth(owner))
                .body(Map.of("merchantId",shop,"terminalId",terminalId,"cashierId",cashier,"openingBalancePesewas",2000))
                .retrieve().toBodilessEntity();
        var paid = http.post().uri(pay).headers(h -> h.setBearerAuth(owner)).header("Idempotency-Key",cashKey)
                .body(cash).retrieve().body(JsonNode.class);
        assertThat(paid.get("status").asString()).isEqualTo("PAID");
        var paidReplay = http.post().uri(pay).headers(h -> h.setBearerAuth(owner)).header("Idempotency-Key",cashKey)
                .body(cash).retrieve().body(JsonNode.class);
        assertThat(paidReplay.get("id")).isEqualTo(paid.get("id"));
        var drawer = http.get().uri(pos+"/shifts/active/"+terminalId).headers(h -> h.setBearerAuth(owner))
                .retrieve().body(JsonNode.class);
        assertThat(drawer.get("expectedCashPesewas").asLong()).isEqualTo(2000+due);
        assertThat(http.get().uri(pos+"/orders/"+orderId+"/receipt").headers(h -> h.setBearerAuth(owner))
                .retrieve().body(JsonNode.class).get("receiptNumber").asString()).isNotBlank();
        http.post().uri(closeTable).headers(h -> h.setBearerAuth(waiter)).retrieve().toBodilessEntity();
        var closed = http.get().uri(room+"/tables").headers(h -> h.setBearerAuth(waiter))
                .retrieve().body(JsonNode.class).get(0);
        assertThat(closed.get("id").asString()).isEqualTo(table);
        assertThat(closed.get("status").asString()).isEqualTo("DIRTY");


    }
}
