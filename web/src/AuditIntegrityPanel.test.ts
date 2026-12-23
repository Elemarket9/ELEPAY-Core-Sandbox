import { describe, expect, it } from "vitest";
import { auditIntegrityLabel, postureSummaryLabel, type SecurityPosture } from "./AuditIntegrityPanel";

describe("audit integrity status", () => {
  const report = { valid: true, entriesVerified: 2, failure: null, chainHead: "head", checkpoints: [] };
  const check = { id: "checkpoint", lastEntryId: 2, signatureVersion: 2, keyTrusted: true, signatureValid: true, chainMatches: true };

  it("does not call an unsigned audit chain verified", () => {
    expect(auditIntegrityLabel(report)).toBe("No signed checkpoint verified");
    expect(auditIntegrityLabel({ ...report, entriesVerified: 0 })).toBe("No audit entries yet");
  });

  it("requires a trusted signature and matching chain", () => {
    expect(auditIntegrityLabel({ ...report, checkpoints: [check] })).toBe("Audit integrity verified");
    expect(auditIntegrityLabel({ ...report, checkpoints: [{ ...check, keyTrusted: false }] })).toBe("Audit integrity check failed");
    expect(auditIntegrityLabel({ ...report, valid: false })).toBe("Audit integrity check failed");
  });
});

describe("security and post-quantum posture summary", () => {
  const basePosture: SecurityPosture = {
    productionMode: true,
    environment: "production",
    crypto: {
      signatureSuite: "HYBRID_MLDSA65_ED25519",
      signatureQuantumSafe: true,
      kemSuite: "HYBRID_X25519_MLKEM768",
      kemQuantumSafe: true,
      tlsProvider: "bcjsse-tls13-X25519MLKEM768+X25519",
      tlsNamedGroups: ["X25519MLKEM768", "X25519"],
      tlsHybridPqEnabled: true,
      tlsPqMandatory: false,
      deniedSuites: [],
    },
    nativeAuthTokens: {
      algorithm: "ES256",
      quantumSafe: false,
      keyId: "es256-test",
      ephemeral: false,
      hs256TransitionClosed: true,
    },
    auditIntegrity: { signingKeyId: "0123456789abcdef", signingAlgorithm: "HYBRID_MLDSA65_ED25519", pinnedCheckpointKeyCount: 1 },
    vaultKeyRing: { currentKeyId: "mk-1", keyCount: 1, ephemeral: false },
    moneyControls: { allWired: true, components: { Wallets: [], Payouts: [] } },
    guardrails: {
      requestSigningEnforced: true,
      requestSigningV2Required: true,
      edgeProtectionEnabled: true,
      sharedRateLimitsRequired: true,
      adminSecurityKeyRequired: true,
      stepUpEnforced: true,
      dbSslMode: "verify-full",
      redisSslEnabled: true,
    },
  };

  it("reports hybrid PQ active and upgrades label when native auth tokens use ML-DSA", () => {
    expect(postureSummaryLabel(basePosture)).toBe("Hybrid post-quantum active");
    expect(postureSummaryLabel({
      ...basePosture,
      nativeAuthTokens: { ...basePosture.nativeAuthTokens, algorithm: "ML-DSA-65", quantumSafe: true },
    })).toBe("Post-quantum ready (including auth tokens)");
  });

  it("flags classical downgrades and missing money-movement controls", () => {
    expect(postureSummaryLabel({
      ...basePosture,
      crypto: { ...basePosture.crypto, kemQuantumSafe: false },
    })).toBe("Degraded: classical cryptography active");
    expect(postureSummaryLabel({
      ...basePosture,
      moneyControls: { allWired: false, components: { Payouts: ["SanctionsScreener"] } },
    })).toBe("Attention: missing money-movement controls");
  });
});
