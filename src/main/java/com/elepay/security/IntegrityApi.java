package com.elepay.security;

import com.elepay.common.ApiException;
import com.elepay.common.AuditCheckpoints;
import com.elepay.common.IntegrityKeys;
import com.elepay.common.MoneyControlsReport;
import com.elepay.common.RuntimeMode;
import com.elepay.identity.Actor;
import com.elepay.security.pqc.CryptoSuites;
import com.elepay.security.pqc.HybridKem;
import com.elepay.security.pqc.PqcKeys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Audit integrity: published verification keys, signed/sealed checkpoints, verification report, and live PQC posture. */
@RestController
@RequestMapping("/v1")
class IntegrityApi {
    private final IntegrityKeys keys;
    private final AuditCheckpoints checkpoints;
    private final CryptoSuites cryptoSuites;
    private final NativeTokenKeyRing nativeTokenKeyRing;
    private final MasterKeyRing masterKeyRing;
    private final ObjectProvider<TransportSecurityContextFactory> tlsFactory;
    private final ObjectProvider<MoneyControlsReport> moneyControls;
    private final Environment env;
    private final ObjectMapper json;

    IntegrityApi(IntegrityKeys keys,
                 AuditCheckpoints checkpoints,
                 CryptoSuites cryptoSuites,
                 NativeTokenKeyRing nativeTokenKeyRing,
                 MasterKeyRing masterKeyRing,
                 ObjectProvider<TransportSecurityContextFactory> tlsFactory,
                 ObjectProvider<MoneyControlsReport> moneyControls,
                 Environment env,
                 ObjectMapper json) {
        this.keys = keys;
        this.checkpoints = checkpoints;
        this.cryptoSuites = cryptoSuites;
        this.nativeTokenKeyRing = nativeTokenKeyRing;
        this.masterKeyRing = masterKeyRing;
        this.tlsFactory = tlsFactory;
        this.moneyControls = moneyControls;
        this.env = env;
        this.json = json;
    }

    public record SealCheckpointRequest(String x25519Public, String mlkem768Public, String context) {}

    public record SealedCheckpointResponse(
            UUID checkpointId,
            long lastEntryId,
            String signatureAlgorithm,
            String signatureKeyId,
            String kemSuite,
            String recipientKeyId,
            String recipientFingerprint,
            String aad,
            String envelopeBase64) {}

    public record CryptoPosture(
            String signatureSuite,
            boolean signatureQuantumSafe,
            String kemSuite,
            boolean kemQuantumSafe,
            String tlsProvider,
            List<String> tlsNamedGroups,
            boolean tlsHybridPqEnabled,
            boolean tlsPqMandatory,
            Set<String> deniedSuites) {}

    public record NativeAuthTokenPosture(
            String algorithm,
            boolean quantumSafe,
            String keyId,
            boolean ephemeral,
            boolean hs256TransitionClosed) {}

    public record AuditIntegrityPosture(
            String signingKeyId,
            String signingAlgorithm,
            int pinnedCheckpointKeyCount) {}

    public record VaultKeyRingPosture(
            String currentKeyId,
            int keyCount,
            boolean ephemeral) {}

    public record MoneyControlsPosture(
            boolean allWired,
            Map<String, List<String>> components) {}

    public record GuardrailsPosture(
            boolean requestSigningEnforced,
            boolean requestSigningV2Required,
            boolean edgeProtectionEnabled,
            boolean sharedRateLimitsRequired,
            boolean adminSecurityKeyRequired,
            boolean stepUpEnforced,
            String dbSslMode,
            boolean redisSslEnabled) {}

    public record SecurityPosture(
            boolean productionMode,
            String environment,
            CryptoPosture crypto,
            NativeAuthTokenPosture nativeAuthTokens,
            AuditIntegrityPosture auditIntegrity,
            VaultKeyRingPosture vaultKeyRing,
            MoneyControlsPosture moneyControls,
            GuardrailsPosture guardrails) {}

    /** Every public key ELEPAY has signed audit checkpoints with (Ed25519 and ML-DSA-65), for auditors to pin. */
    @GetMapping("/public/integrity/keys")
    public Map<String, Object> publicKeys() {
        return Map.of("current", keys.signingKeyId(), "keys", checkpoints.publicKeyRecords());
    }

    @PostMapping("/ops/audit/checkpoints")
    public AuditCheckpoints.Checkpoint checkpoint() {
        Actor.current().require(com.elepay.identity.Duty.RISK);
        return checkpoints.create().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.CONFLICT, "No new audit entries since the last checkpoint"));
    }

    @GetMapping("/ops/audit/checkpoints/latest")
    public AuditCheckpoints.Checkpoint latestCheckpoint() {
        Actor.current().require(com.elepay.identity.Duty.VIEW_RISK);
        return checkpoints.latest().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "No signed audit checkpoint exists"));
    }

    /** Seals the latest signed audit checkpoint for off-site archival using the configured PQ hybrid KEM suite. */
    @PostMapping("/ops/audit/checkpoints/latest/sealed")
    public SealedCheckpointResponse sealLatestCheckpoint(@RequestBody SealCheckpointRequest request) {
        Actor.current().require(com.elepay.identity.Duty.VIEW_RISK);
        if (request == null) {
            throw ApiException.badRequest("invalid_kem_recipient", "Recipient public keys are required");
        }
        AuditCheckpoints.Checkpoint latest = checkpoints.latest().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "No signed audit checkpoint exists"));
        HybridKem.PublicKeys recipient;
        try {
            recipient = HybridKem.PublicKeys.parse(request.x25519Public(), request.mlkem768Public());
        } catch (PqcKeys.InvalidKeyParameterException | IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_kem_recipient", "Invalid KEM recipient public key: " + e.getMessage());
        }
        byte[] payload;
        try {
            payload = json.writeValueAsBytes(latest);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Could not serialize audit checkpoint for sealing", e);
        }
        String suffix = request.context() != null && !request.context().isBlank() ? ":" + request.context().trim() : "";
        String aad = "elepay-audit-checkpoint-export:" + latest.id() + suffix;
        byte[] sealed;
        try {
            sealed = HybridKem.seal(cryptoSuites.kemSuite(), recipient, payload, aad.getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_kem_recipient", e.getMessage());
        }
        return new SealedCheckpointResponse(
                latest.id(),
                latest.lastEntryId(),
                latest.algorithm(),
                latest.keyId(),
                cryptoSuites.kemSuite().id(),
                recipient.keyId(),
                recipient.fingerprint(),
                aad,
                HybridKem.toBase64(sealed));
    }

    @GetMapping("/ops/audit/verify")
    public AuditCheckpoints.Report verify() {
        Actor.current().require(com.elepay.identity.Duty.VIEW_RISK);
        return checkpoints.verify();
    }

    /** Live non-secret summary of cryptographic suites, PQ readiness, money controls, and security guardrails. */
    @GetMapping("/ops/security/posture")
    public SecurityPosture securityPosture() {
        Actor.current().require(com.elepay.identity.Duty.VIEW_RISK);
        boolean prod = RuntimeMode.isProduction(env);
        String declaredEnv = env.getProperty("elepay.environment", "");
        String environment = declaredEnv.isBlank() ? (prod ? "production" : "non-production") : declaredEnv.trim();

        var sigSuite = cryptoSuites.signatureSuite();
        var kemSuite = cryptoSuites.kemSuite();
        List<String> groups = cryptoSuites.tlsNamedGroups();
        Set<String> hybridGroupNames = Set.of("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024");
        boolean hasHybridGroup = groups.stream().anyMatch(hybridGroupNames::contains);
        boolean pqMandatory = !groups.isEmpty() && groups.stream().allMatch(hybridGroupNames::contains);
        String tlsProviderName = tlsFactory.stream().findFirst()
                .map(TransportSecurityContextFactory::name)
                .orElse(env.getProperty("elepay.crypto.tls.provider", "hybrid-pq"));

        String tokenAlg = nativeTokenKeyRing.currentSigner().algorithm();
        String pinsRaw = env.getProperty("elepay.integrity.trusted-checkpoint-keys", "");
        int pinCount = (int) Arrays.stream(pinsRaw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .count();

        Map<String, List<String>> controlsByComponent = new TreeMap<>();
        boolean allWired = true;
        for (MoneyControlsReport report : moneyControls.orderedStream().toList()) {
            List<String> missing = List.copyOf(report.missingMoneyControls());
            controlsByComponent.put(report.moneyComponentName(), missing);
            if (!missing.isEmpty()) allWired = false;
        }
        for (String required : CriticalControlsCheck.REQUIRED_COMPONENTS) {
            if (!controlsByComponent.containsKey(required)) {
                controlsByComponent.put(required, List.of("<bean missing>"));
                allWired = false;
            }
        }

        return new SecurityPosture(
                prod,
                environment,
                new CryptoPosture(
                        sigSuite.id(),
                        sigSuite.usesMlDsa(),
                        kemSuite.id(),
                        kemSuite.usesMlKem(),
                        tlsProviderName,
                        groups,
                        hasHybridGroup,
                        pqMandatory,
                        cryptoSuites.deniedSuites()),
                new NativeAuthTokenPosture(
                        tokenAlg,
                        tokenAlg.startsWith("ML-DSA-"),
                        nativeTokenKeyRing.currentSigner().keyId(),
                        nativeTokenKeyRing.ephemeral(),
                        !nativeTokenKeyRing.hs256Accepted(Instant.now())),
                new AuditIntegrityPosture(
                        keys.signingKeyId(),
                        sigSuite.id(),
                        pinCount),
                new VaultKeyRingPosture(
                        masterKeyRing.currentKeyId(),
                        masterKeyRing.keyIds().size(),
                        masterKeyRing.ephemeral()),
                new MoneyControlsPosture(allWired, new LinkedHashMap<>(controlsByComponent)),
                new GuardrailsPosture(
                        env.getProperty("elepay.security.request-signing.enforce", Boolean.class, false),
                        env.getProperty("elepay.security.request-signing.require-v2", Boolean.class, false),
                        env.getProperty("elepay.edge.enabled", Boolean.class, true),
                        env.getProperty("elepay.rate-limits.shared-required", Boolean.class, false),
                        env.getProperty("elepay.auth.security-key.required", Boolean.class, false),
                        env.getProperty("elepay.auth.step-up.enforced", Boolean.class, true),
                        env.getProperty("elepay.datasource.ssl-mode", "").trim(),
                        env.getProperty("spring.data.redis.ssl.enabled", Boolean.class, false)));
    }
}
