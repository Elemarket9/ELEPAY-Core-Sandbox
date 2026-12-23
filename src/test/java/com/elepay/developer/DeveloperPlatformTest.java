package com.elepay.developer;

import static org.junit.jupiter.api.Assertions.*;

import com.elepay.common.HmacVerification;
import com.elepay.outbox.Webhooks;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class DeveloperPlatformTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void testSnippetGenerationForMultipleLanguagesAndActions() {
        DeveloperService service = new DeveloperService(null, null, null, json, null, null);

        String sentinelKey = "credential-must-not-be-echoed";
        String sentinelHost = "https://configured.example.invalid";

        for (String language : List.of("nodejs", "python")) {
            var create = service.generateSnippet("create_checkout", language, sentinelKey, sentinelHost);
            assertEquals(language, create.language());
            assertTrue(create.code().contains("/v1/merchants/"));
            assertTrue(create.code().contains("/checkouts"));
            assertTrue(create.code().contains("orderReference"));
            assertTrue(create.code().contains("ELEPAY_IDEMPOTENCY_KEY"));
            assertTrue(create.code().contains("elepay-request:v2"));
            assertTrue(create.code().contains("X-Elepay-Signature-Version"));
            assertFalse(create.code().contains(sentinelKey) || create.code().contains(sentinelHost));
            assertFalse(create.code().contains("returnUrl") || create.code().contains("@elepay/sdk"));
            var status = service.generateSnippet("verify_payment", language, null, null);
            assertTrue(status.code().contains("/orders/"));
            assertTrue(status.code().contains("subtotal"));
            var refund = service.generateSnippet("create_refund", language, null, null);
            assertTrue(refund.code().contains("/allocations/"));
        }
        var setup = service.generateSnippet("register_webhook", "nodejs", null, null);
        assertEquals("text", setup.language());
        assertTrue(setup.code().contains("Developer → Webhooks"));
        assertTrue(setup.code().contains("Elepay-Event-Id"));
        assertEquals("nodejs", service.generateSnippet("create_checkout", "curl", null, null).language());
    }

    @Test
    void testWebhookSignatureAndVerification() {
        String secret = "whsec_0123456789abcdef0123456789abcdef";
        String payload = "{\"event\":\"checkout.paid\",\"reference\":\"chk_test123\",\"amount\":25000}";
        long timestamp = 1732250000L;

        String signature = Webhooks.sign(secret, timestamp + "." + payload);
        assertNotNull(signature);
        assertFalse(signature.isBlank());

        // Verify with HmacVerification
        boolean isValid = HmacVerification.verify(secret, timestamp + "." + payload, signature);
        assertTrue(isValid, "HMAC signature generated for webhook must match verification");

        // Verify tampering fails
        boolean tampered = HmacVerification.verify(secret, timestamp + "." + payload + "tampered", signature);
        assertFalse(tampered, "Tampered payload must fail HMAC verification");
    }

    @Test
    void testOpenApiSummary() {
        DeveloperService service = new DeveloperService(null, null, null, json, null, null);
        DeveloperController controller = new DeveloperController(service);

        Map<String, Object> summary = controller.openApiSummary();
        assertNotNull(summary);
        assertEquals("ELEPAY Developer Platform", summary.get("platform"));
        assertEquals("1.0.0", summary.get("version"));
        assertEquals("/v3/api-docs", summary.get("openApiDocsUrl"));

        @SuppressWarnings("unchecked")
        List<String> events = (List<String>) summary.get("supportedEvents");
        assertTrue(events.contains("checkout.paid"));
        assertTrue(events.contains("refund.completed"));
        assertTrue(events.contains("dispute.opened"));

        @SuppressWarnings("unchecked")
        Map<String, Object> auth = (Map<String, Object>) summary.get("authentication");
        @SuppressWarnings("unchecked")
        List<String> formats = (List<String>) auth.get("formats");
        assertTrue(formats.containsAll(List.of("pk_live_...", "sk_live_...", "payout_live_...", "pk_test_...", "sk_test_...", "payout_test_...")));
        assertFalse(formats.contains("ek_live_..."));
    }

    @Test
    void testApiKeyValidationConstraints() {
        assertTrue(DeveloperService.ALLOWED_SCOPES.containsAll(List.of("view", "collect", "refund")));
        assertTrue(DeveloperService.ALLOWED_SCOPES.contains("withdraw"));
        assertTrue(DeveloperService.ALLOWED_SCOPES.contains("payouts"));
        assertFalse(DeveloperService.ALLOWED_SCOPES.contains("admin_superuser"));
    }

    @Test
    void rotateApiKeyRejectsDeviceKeysBeforeRevoking() {
        var access = org.mockito.Mockito.mock(com.elepay.merchant.MerchantAccess.class);
        var apiKeys = org.mockito.Mockito.mock(com.elepay.identity.ApiKeys.class);
        var audit = org.mockito.Mockito.mock(com.elepay.common.Audit.class);
        UUID merchantId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();

        org.mockito.Mockito.when(apiKeys.rotationSource(merchantId, keyId))
                .thenReturn(java.util.Optional.of(new com.elepay.identity.ApiKeys.RotationSource(
                        "live", List.of("collect", "view"), "Kitchen Screen", "kitchen", List.of())));

        DeveloperService service = new DeveloperService(null, access, audit, json, apiKeys, null);
        com.elepay.common.ApiException ex = assertThrows(com.elepay.common.ApiException.class,
                () -> service.rotateApiKey(merchantId, keyId, "New label", "owner-1"));
        assertEquals("device_key_not_rotatable", ex.code());
        org.mockito.Mockito.verify(apiKeys, org.mockito.Mockito.never()).revoke(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(apiKeys, org.mockito.Mockito.never()).expireAfter(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void replayDeliveryRejectsInactiveWebhookAndUsesCurrentEndpointUrl() {
        var db = org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        var access = org.mockito.Mockito.mock(com.elepay.merchant.MerchantAccess.class);
        var audit = org.mockito.Mockito.mock(com.elepay.common.Audit.class);
        var webhooks = org.mockito.Mockito.mock(Webhooks.class);
        UUID merchantId = UUID.randomUUID();
        UUID logId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();

        var oldLog = new DeveloperService.WebhookDeliveryLogView(
                logId, UUID.randomUUID(), endpointId, null, merchantId, "ping",
                "https://old.example.com/hook", "{}", "{\"event\":\"ping\"}",
                200, null, "ok", 10, "DELIVERED", 1, false, java.time.OffsetDateTime.now());

        DeveloperService service = new DeveloperService(db, access, audit, json, null, webhooks) {
            @Override
            public WebhookDeliveryLogView getDeliveryLog(UUID m, UUID l) {
                return oldLog;
            }
        };

        // 1. Deactivated webhook must be rejected with 409 webhook_inactive
        org.mockito.Mockito.when(webhooks.endpoint(merchantId, endpointId))
                .thenReturn(java.util.Optional.of(new Webhooks.EndpointView(
                        endpointId, "https://new.example.com/hook", "whsec_test", "live",
                        "desc", List.of("*"), false, 0, null, java.time.OffsetDateTime.now())));

        com.elepay.common.ApiException ex = assertThrows(com.elepay.common.ApiException.class,
                () -> service.replayDelivery(merchantId, logId, "owner-1"));
        assertEquals("webhook_inactive", ex.code());
        org.mockito.Mockito.verify(webhooks, org.mockito.Mockito.never())
                .sendSigned(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());

        // 2. Active webhook with updated URL must deliver to the current endpoint URL, not old.requestUrl()
        org.mockito.Mockito.when(webhooks.endpoint(merchantId, endpointId))
                .thenReturn(java.util.Optional.of(new Webhooks.EndpointView(
                        endpointId, "https://new.example.com/hook", "whsec_test", "live",
                        "desc", List.of("*"), true, 0, null, java.time.OffsetDateTime.now())));
        org.mockito.Mockito.when(webhooks.destinationProblem("https://new.example.com/hook")).thenReturn(null);
        org.mockito.Mockito.when(webhooks.sendSigned(
                org.mockito.ArgumentMatchers.eq("https://new.example.com/hook"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("{\"event\":\"ping\"}"))).thenReturn(200);

        var replayed = service.replayDelivery(merchantId, logId, "owner-1");
        assertTrue(replayed.success());
        assertEquals(200, replayed.statusCode());
        org.mockito.Mockito.verify(webhooks).sendSigned(
                org.mockito.ArgumentMatchers.eq("https://new.example.com/hook"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("{\"event\":\"ping\"}"));
    }

    @Test
    void normalizeEnvironmentRejectsUnknownValuesInsteadOfCoercingToLive() {
        assertEquals("live", DeveloperService.normalizeEnvironment(null));
        assertEquals("live", DeveloperService.normalizeEnvironment("  "));
        assertEquals("live", DeveloperService.normalizeEnvironment("LIVE"));
        assertEquals("test", DeveloperService.normalizeEnvironment(" Test "));

        for (String bad : List.of("sandbox", "staging", "dev", "tst", "prod")) {
            com.elepay.common.ApiException ex = assertThrows(com.elepay.common.ApiException.class,
                    () -> DeveloperService.normalizeEnvironment(bad));
            assertEquals("invalid_environment", ex.code());
        }
    }

    @Test
    void createApiKeyAndRotateGateLiveCredentialsOnActiveMerchant() {
        var access = org.mockito.Mockito.mock(com.elepay.merchant.MerchantAccess.class);
        var apiKeys = org.mockito.Mockito.mock(com.elepay.identity.ApiKeys.class);
        var audit = org.mockito.Mockito.mock(com.elepay.common.Audit.class);
        var webhooks = org.mockito.Mockito.mock(Webhooks.class);
        UUID merchantId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        DeveloperService service = new DeveloperService(null, access, audit, json, apiKeys, webhooks);

        for (String status : List.of("pending_review", "rejected", "suspended")) {
            org.mockito.Mockito.when(access.find(merchantId)).thenReturn(java.util.Optional.of(
                    new com.elepay.merchant.MerchantAccess.Merchant(merchantId, "Test Shop", "merchant", status, "123456", 100, 0, 24)));

            var ex = assertThrows(com.elepay.common.ApiException.class,
                    () -> service.createApiKey(merchantId, "live-key", "live", List.of("view", "collect"), "owner-1"));
            assertEquals("merchant_not_active", ex.code());

            org.mockito.Mockito.when(apiKeys.rotationSource(merchantId, keyId))
                    .thenReturn(java.util.Optional.of(new com.elepay.identity.ApiKeys.RotationSource(
                            "live", List.of("view", "collect"), "Old", "secret", List.of())));
            var rotEx = assertThrows(com.elepay.common.ApiException.class,
                    () -> service.rotateApiKey(merchantId, keyId, "New", "owner-1"));
            assertEquals("merchant_not_active", rotEx.code());
        }
        org.mockito.Mockito.verify(apiKeys, org.mockito.Mockito.never())
                .createForEnvironment(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(apiKeys, org.mockito.Mockito.never())
                .expireAfter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        // Test keys remain allowed while pending_review so developers can integrate early in isolated test deployments.
        org.mockito.Mockito.when(access.find(merchantId)).thenReturn(java.util.Optional.of(
                new com.elepay.merchant.MerchantAccess.Merchant(merchantId, "Test Shop", "merchant", "pending_review", "123456", 100, 0, 24)));
        org.mockito.Mockito.when(apiKeys.createForEnvironment(
                org.mockito.ArgumentMatchers.eq(merchantId), org.mockito.ArgumentMatchers.eq("test-key"),
                org.mockito.ArgumentMatchers.eq("test"), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("owner-1")))
                .thenReturn(new com.elepay.identity.ApiKeys.EnvironmentKey(
                        UUID.randomUUID(), "sk_test_1234", "sk_test_1234_secret", "test", List.of("view"), "sec_123", "secret", List.of()));
        var testKey = service.createApiKey(merchantId, "test-key", "test", List.of("view"), "owner-1");
        assertEquals("test", testKey.environment());

        // registerWebhook rejects unknown environments instead of silently creating live webhooks.
        var whEx = assertThrows(com.elepay.common.ApiException.class,
                () -> service.registerWebhook(merchantId, "https://example.com/hook", "staging", List.of("*"), "desc", "owner-1"));
        assertEquals("invalid_environment", whEx.code());
        org.mockito.Mockito.verify(webhooks, org.mockito.Mockito.never())
                .registerEndpoint(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void requestDtosDelegateEnvironmentValidationToServiceAndListEndpointsNormalize() {
        var validator = jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator();
        assertTrue(validator.validate(new DeveloperController.KeyRequest("k", "LIVE", List.of("view"))).isEmpty());
        assertTrue(validator.validate(new DeveloperController.KeyRequest("k", "staging", List.of("view"))).isEmpty());
        assertTrue(validator.validate(new DeveloperController.WebhookRegisterRequest(
                "https://example.com/hook", "TEST", "desc", List.of("checkout.paid"))).isEmpty());
        assertTrue(validator.validate(new DeveloperController.WebhookRegisterRequest(
                "https://example.com/hook", "sandbox", "desc", List.of("*"))).isEmpty());

        var access = org.mockito.Mockito.mock(com.elepay.merchant.MerchantAccess.class);
        var apiKeys = org.mockito.Mockito.mock(com.elepay.identity.ApiKeys.class);
        var webhooks = org.mockito.Mockito.mock(Webhooks.class);
        UUID merchantId = UUID.randomUUID();
        DeveloperService service = new DeveloperService(null, access, null, json, apiKeys, webhooks);

        org.mockito.Mockito.when(apiKeys.listWithEnvironment(merchantId, null)).thenReturn(List.of());
        org.mockito.Mockito.when(apiKeys.listWithEnvironment(merchantId, "test")).thenReturn(List.of());
        org.mockito.Mockito.when(webhooks.endpoints(merchantId, null)).thenReturn(List.of());
        org.mockito.Mockito.when(webhooks.endpoints(merchantId, "live")).thenReturn(List.of());

        assertTrue(service.listApiKeys(merchantId, null).isEmpty());
        assertTrue(service.listApiKeys(merchantId, "  ").isEmpty());
        assertTrue(service.listApiKeys(merchantId, "TEST").isEmpty());
        org.mockito.Mockito.verify(apiKeys).listWithEnvironment(merchantId, "test");

        var badKeyEnv = assertThrows(com.elepay.common.ApiException.class, () -> service.listApiKeys(merchantId, "staging"));
        assertEquals("invalid_environment", badKeyEnv.code());

        assertTrue(service.listWebhooks(merchantId, null).isEmpty());
        assertTrue(service.listWebhooks(merchantId, "LIVE").isEmpty());
        org.mockito.Mockito.verify(webhooks).endpoints(merchantId, "live");

        var badWhEnv = assertThrows(com.elepay.common.ApiException.class, () -> service.listWebhooks(merchantId, "prod"));
        assertEquals("invalid_environment", badWhEnv.code());
    }

    @Test
    void validateEventTypesAcceptsSupportedPatternsAndRejectsUnknownEvents() {
        var valid = DeveloperService.validateEventTypes(
                List.of("*", "checkout.*", "refund.completed", "fx.transfer.paid", "checkout.*"));
        assertEquals(List.of("*", "checkout.*", "refund.completed", "fx.transfer.paid"), valid);

        for (List<String> bad : List.of(
                List.of("unknown.event"),
                List.of("unknown.*"),
                List.of("checkout.nonexistent"),
                List.of("   "),
                java.util.Arrays.asList("checkout.paid", null))) {
            var ex = assertThrows(com.elepay.common.ApiException.class,
                    () -> DeveloperService.validateEventTypes(bad));
            assertEquals("invalid_event_type", ex.code());
        }

        var access = org.mockito.Mockito.mock(com.elepay.merchant.MerchantAccess.class);
        var audit = org.mockito.Mockito.mock(com.elepay.common.Audit.class);
        var webhooks = org.mockito.Mockito.mock(Webhooks.class);
        UUID merchantId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();
        DeveloperService service = new DeveloperService(null, access, audit, json, null, webhooks);

        var regEx = assertThrows(com.elepay.common.ApiException.class,
                () -> service.registerWebhook(merchantId, "https://example.com/hook", "test",
                        List.of("checkout.paid", "bogus.event"), "desc", "owner-1"));
        assertEquals("invalid_event_type", regEx.code());

        org.mockito.Mockito.when(webhooks.endpoint(merchantId, endpointId))
                .thenReturn(java.util.Optional.of(new Webhooks.EndpointView(
                        endpointId, "https://example.com/hook", "whsec_test", "test",
                        "desc", List.of("*"), true, 0, null, java.time.OffsetDateTime.now())));
        var updEx = assertThrows(com.elepay.common.ApiException.class,
                () -> service.updateWebhook(merchantId, endpointId, null, List.of("bogus.*"), null, null));
        assertEquals("invalid_event_type", updEx.code());
        org.mockito.Mockito.verify(webhooks, org.mockito.Mockito.never()).updateEndpoint(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void revokeKeyReturns404WhenKeyIsMissing() {
        var service = org.mockito.Mockito.mock(DeveloperService.class);
        var controller = new DeveloperController(service);
        UUID merchantId = UUID.randomUUID();
        UUID missingKeyId = UUID.randomUUID();
        org.mockito.Mockito.when(service.revokeApiKey(merchantId, missingKeyId, "owner-1")).thenReturn(false);

        var jwt = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("test-token")
                .header("alg", "none").subject("owner-1").build();
        var auth = new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt, List.of());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            var ex = assertThrows(com.elepay.common.ApiException.class,
                    () -> controller.revokeKey(merchantId, missingKeyId));
            assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, ex.status());
            assertEquals("not_found", ex.code());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void liveWebhookRequiresHttpsAndSupportedLanguagesMatchSnippets() {
        var access = org.mockito.Mockito.mock(com.elepay.merchant.MerchantAccess.class);
        var audit = org.mockito.Mockito.mock(com.elepay.common.Audit.class);
        var webhooks = org.mockito.Mockito.mock(Webhooks.class);
        var service = new DeveloperService(null, access, audit, json, null, webhooks);
        var controller = new DeveloperController(service);
        UUID merchantId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();

        // openApiSummary matches actual StoreApiSnippets languages (nodejs, python)
        assertEquals(List.of("nodejs", "python"), controller.openApiSummary().get("supportedLanguages"));

        // Live webhook rejects plaintext http:// by default
        var regEx = assertThrows(com.elepay.common.ApiException.class,
                () -> service.registerWebhook(merchantId, "http://example.com/hook", "live", List.of("*"), "desc", "owner-1"));
        assertEquals("invalid_url", regEx.code());

        // Live webhook update rejects downgrade to plaintext http:// by default
        org.mockito.Mockito.when(webhooks.endpoint(merchantId, endpointId))
                .thenReturn(java.util.Optional.of(new Webhooks.EndpointView(
                        endpointId, "https://example.com/hook", "whsec_test", "live",
                        "desc", List.of("*"), true, 0, null, java.time.OffsetDateTime.now())));
        var updEx = assertThrows(com.elepay.common.ApiException.class,
                () -> service.updateWebhook(merchantId, endpointId, "http://example.com/hook", null, true, "desc"));
        assertEquals("invalid_url", updEx.code());

        // Non-live test environment still permits http:// for local testing
        var createdTest = service.registerWebhook(merchantId, "http://localhost:9000/hook", "test", List.of("*"), "desc", "owner-1");
        assertEquals("test", createdTest.environment());

        // Explicit allow-http flag permits http:// on live (dev/sandbox/test profiles only)
        service.setAllowHttpWebhooks(true);
        var createdLiveHttp = service.registerWebhook(merchantId, "http://localhost:9000/hook", "live", List.of("*"), "desc", "owner-1");
        assertEquals("live", createdLiveHttp.environment());
    }
}
