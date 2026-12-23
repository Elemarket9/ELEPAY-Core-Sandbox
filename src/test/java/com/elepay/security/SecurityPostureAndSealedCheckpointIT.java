package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.Audit;
import com.elepay.common.AuditCheckpoints;
import com.elepay.security.pqc.CryptoSuites;
import com.elepay.security.pqc.HybridKem;
import com.elepay.security.pqc.PqcKeys;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.ObjectMapper;

class SecurityPostureAndSealedCheckpointIT extends PostgresTestBase {

    @LocalServerPort int port;
    @Autowired Audit audit;
    @Autowired AuditCheckpoints checkpoints;
    @Autowired ObjectMapper json;

    @Test
    void postureReportsActivePqcSuitesAndFourWiredMoneyComponents() {
        var api = new TestApi(port);
        String riskToken = api.token("pqc-posture-risk", "risk_compliance");
        String supportToken = api.token("pqc-posture-support", "support_agent");

        // Non-risk callers are denied.
        assertThat(api.call("GET", "/v1/ops/security/posture", supportToken, null, null).status()).isEqualTo(403);

        var res = api.call("GET", "/v1/ops/security/posture", riskToken, null, null);
        assertThat(res.status()).isEqualTo(200);
        var body = res.body();
        assertThat(body.path("crypto").path("signatureSuite").asText()).isEqualTo("HYBRID_MLDSA65_ED25519");
        assertThat(body.path("crypto").path("signatureQuantumSafe").asBoolean()).isTrue();
        assertThat(body.path("crypto").path("kemSuite").asText()).isEqualTo("HYBRID_X25519_MLKEM768");
        assertThat(body.path("crypto").path("kemQuantumSafe").asBoolean()).isTrue();
        assertThat(body.path("crypto").path("tlsHybridPqEnabled").asBoolean()).isTrue();
        assertThat(body.path("moneyControls").path("allWired").asBoolean()).isTrue();
        assertThat(body.path("moneyControls").path("components").has("Wallets")).isTrue();
        assertThat(body.path("moneyControls").path("components").has("Payouts")).isTrue();
        assertThat(body.path("moneyControls").path("components").has("CheckoutCompletionService")).isTrue();
        assertThat(body.path("moneyControls").path("components").has("CheckoutRefundService")).isTrue();
    }

    @Test
    void sealsLatestCheckpointWithHybridKemAndRejectsBadKeysAndUnauthorizedCallers() throws Exception {
        var api = new TestApi(port);
        audit.record("pqc.seal.test", "audit", "it-seal", Map.of("ok", true));
        checkpoints.create();

        String riskToken = api.token("pqc-seal-risk", "risk_compliance");
        String supportToken = api.token("pqc-seal-support", "support_agent");
        HybridKem.KeyPair recipient = HybridKem.KeyPair.generate();

        var payload = Map.of(
                "x25519Public", PqcKeys.base64(recipient.publicKeys().x25519()),
                "mlkem768Public", PqcKeys.base64(recipient.publicKeys().mlkem768()),
                "context", "bog-audit-it");

        // Non-risk callers are denied.
        assertThat(api.call("POST", "/v1/ops/audit/checkpoints/latest/sealed", supportToken, null, payload).status())
                .isEqualTo(403);

        // Invalid recipient key yields 400 invalid_kem_recipient.
        var bad = api.call("POST", "/v1/ops/audit/checkpoints/latest/sealed", riskToken, null,
                Map.of("x25519Public", "not-a-key", "mlkem768Public", "not-a-key"));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body().path("code").asText()).isEqualTo("invalid_kem_recipient");

        // Valid request seals checkpoint and decrypts cleanly with recipient private keys.
        var ok = api.call("POST", "/v1/ops/audit/checkpoints/latest/sealed", riskToken, null, payload);
        assertThat(ok.status()).isEqualTo(200);
        var body = ok.body();
        assertThat(body.path("kemSuite").asText()).isEqualTo("HYBRID_X25519_MLKEM768");
        assertThat(body.path("recipientKeyId").asText()).isEqualTo(recipient.keyId());
        assertThat(body.path("aad").asText()).endsWith(":bog-audit-it");

        byte[] envelope = HybridKem.fromBase64(body.path("envelopeBase64").asText());
        byte[] opened = HybridKem.open(CryptoSuites.defaults(), recipient, envelope,
                body.path("aad").asText().getBytes(StandardCharsets.UTF_8));
        var decrypted = json.readTree(opened);
        assertThat(decrypted.path("id").asText()).isEqualTo(body.path("checkpointId").asText());
        assertThat(decrypted.path("lastEntryId").asLong()).isEqualTo(body.path("lastEntryId").asLong());
    }
}
